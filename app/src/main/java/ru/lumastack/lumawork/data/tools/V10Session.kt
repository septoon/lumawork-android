package ru.lumastack.lumawork.data.tools

import java.nio.ByteBuffer
import java.time.LocalDateTime
import kotlinx.coroutines.delay

internal interface V10Wire {
    fun write(bytes: ByteArray)
    /** An empty completion is a USB ZLP. A timeout returns null. */
    fun read(timeout: Int): ByteArray?
}

private fun Byte.unsigned() = toInt() and 255
private fun ByteArray.checksum(): Byte {
    var xor = 0
    for (i in 1 until size) xor = xor xor this[i].unsigned()
    return xor.toByte()
}

internal class V10Session(
    private val wire: V10Wire,
    private val onProgress: suspend (String, Int?, String) -> Unit,
    private val pause: suspend (Long) -> Unit = { delay(it) },
    private val now: () -> LocalDateTime = LocalDateTime::now,
    private val trace: (String) -> Unit = {},
) {
    private var buffer = byteArrayOf()
    private var cursor = 0
    private var sequence = 0
    private var confirmed = 0
    private var commandName = "Проверка связи"


    private suspend fun report(message: String, percent: Int?, detail: String = message) {
        onProgress(message, percent, detail)
    }

    private fun receive(timeout: Int = 5000): Int {
        if (cursor < buffer.size) return buffer[cursor++].unsigned()
        // VM20 sends a zero-length packet after replies, including the initial 0x52.
        // Drain it without retransmitting the command or extending the deadline.
        val deadline = System.nanoTime() + timeout * 1_000_000L
        var remaining = timeout
        while (remaining > 0) {
            val packet = wire.read(remaining) ?: return -1
            if (packet.isNotEmpty()) {
                buffer = packet
                cursor = 1
                return packet[0].unsigned()
            }
            remaining = ((deadline - System.nanoTime() + 999_999L) / 1_000_000L).toInt()
        }
        return -1
    }

    private fun expect(value: Int, timeout: Int = 5000) {
        val actual = receive(timeout)
        check(actual >= 0) { "Тайм-аут USB ($timeout мс), ожидался %02X.".format(value) }
        check(actual == value) { "USB: получен %02X, ожидался %02X.".format(actual, value) }
    }

    private fun control(code: Int) = wire.write(byteArrayOf(code.toByte()))

    private fun query(code: Int, expected: Int, label: String, timeout: Int = 5000): Int {
        commandName = "0x%02X · $label".format(code)
        trace("VM20 · $label · OUT 0x%02X · ожидается 0x%02X · лимит $timeout мс".format(code, expected))
        control(code)
        val started = System.nanoTime()
        val reply = receive(timeout)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        val detail = if (reply < 0) "нет ответа" else "IN 0x%02X".format(reply)
        trace("VM20 · $label · $detail за $elapsedMs мс")
        return reply
    }

    suspend fun install(stage: V10Stage, blocks: List<ByteArray>) {
        try {
            transfer(stage, blocks)
        } finally {
            trace("VM20 · последняя команда: $commandName · подтверждено блоков $confirmed/${blocks.size}")
        }
    }

    private suspend fun transfer(stage: V10Stage, blocks: List<ByteArray>) {
        val required = if (stage == V10Stage.Vos) 0x10 else 0x11
        report("Проверка связи с пинпадом…", null, "VM20 · требуемый режим 0x%02X · блоков ${blocks.size}".format(required))
        commandName = "0x4F"
        trace("VM20 · OUT 0x4F · пауза 410 мс")
        control(0x4f)
        pause(410)
        var first = query(0x51, 0x52, "Проверка связи 1/2", 430)
        if (first < 0) first = query(0x51, 0x52, "Проверка связи 2/2")
        check(first >= 0) { "Пинпад не ответил на оба запроса связи (0x51 → 0x52)." }
        check(first == 0x52) { "Неожиданный ответ VM20: %02X.".format(first) }
        pause(10)
        val mode = query(0x54, required, "Режим загрузчика")
        check(mode >= 0) { "Нет ответа на запрос режима VM20." }
        report("Проверка режима загрузки…", null, "Режим %02X · требуется %02X".format(mode, required))
        check(mode == required) { "Режим пинпада не соответствует этапу «${if (stage == V10Stage.App) "Приложение" else stage.title}». Проверьте экран V10." }
        pause(120)
        val ready = query(0x51, 0x52, "Готовность к передаче")
        check(ready == 0x52) { "Пинпад не подтвердил готовность к передаче файла." }
        pause(120)
        commandName = "0x50"
        trace("VM20 · OUT 0x50 · переход к передаче файла")
        control(0x50)
        pause(6)
        if (stage == V10Stage.Vos) writeVos(blocks) else writeImage(stage, blocks)
    }

    private fun send(header: ByteArray, payload: ByteArray) {
        val bytes = header + payload
        wire.write(bytes + bytes.checksum())
    }

    // USB reads can split a frame or coalesce the final progress and completion frames.
    private fun response(header: ByteArray): List<Int> {
        expect(2, 15000)
        var xor = 0
        for (byte in header) {
            expect(byte.unsigned())
            xor = xor xor byte.unsigned()
        }
        expect(0)
        val size = receive()
        check(size in 0..3) { "Некорректный размер ответа VM20 ($size)." }
        xor = xor xor size
        val data = List(size) {
            val value = receive()
            check(value >= 0) { "Неполный ответ VM20." }
            xor = xor xor value
            value
        }
        expect(xor)
        return data
    }

    private suspend fun command(code: Int, payload: ByteArray = byteArrayOf()) {
        commandName = "0x%02X · пакет $sequence".format(code)
        val header = byteArrayOf(sequence++.toByte(), 0x80.toByte(), code.toByte())
        send(byteArrayOf(2) + header + shortBytes(payload.size), payload)
        if (code == 0x8f) return // Reboot has no reply.
        val expected = if (code == 0xad) listOf(0, 0, 100) else listOf(0)
        repeat(102) {
            val reply = response(header)
            if (reply == expected) return
            check(code in 0xa6..0xa7 && reply.size == 2 && reply[0] == 1 && reply[1] in 0..100) {
                "Команда %02X, ответ $reply.".format(code)
            }
            val operation = if (code == 0xa6) "Стирание VOS" else "Стирание APP"
            report(operation, reply[1], "$operation · ${reply[1]}%")
        }
        error("Нет подтверждения подготовки памяти.")
    }

    private suspend fun writeImage(stage: V10Stage, blocks: List<ByteArray>) {
        sequence = if (stage == V10Stage.Boot) 0 else 0x17
        val time = now()
        val clock = listOf(time.year % 100, time.monthValue, time.dayOfMonth, time.hour,
            time.minute, time.second, time.dayOfWeek.value % 7).map { ((it / 10) * 16 + it % 10).toByte() }
        command(0xa5, clock.toByteArray())
        val size = blocks.sumOf { it.size }
        report("Подготовка памяти", 0, "Подготовка памяти · ${size} байт")
        command(if (stage == V10Stage.Boot) 0xa6 else 0xa7, intBytes(size))
        val target = if (stage == V10Stage.Boot) "VOS · загрузчик" else "APP"
        blocks.forEachIndexed { index, block ->
            report("Загрузка $target", index * 8192 * 100 / size,
                "AB · блок ${index + 1}/${blocks.size} · ${block.size} байт")
            command(0xab, block)
            confirmed++
        }
        report("Проверка записи", null, "AD · проверка записи пинпадом")
        command(0xad)
        report("Запись подтверждена", 100)
        pause(1200)
        sequence++
        command(0x8f)
        pause(100)
    }

    private suspend fun writeVos(blocks: List<ByteArray>) {
        blocks.forEachIndexed { index, block ->
            val size = minOf(8192, V10Stage.Vos.size - index * 8192)
            report("Загрузка VOS", index * 8192 * 100 / V10Stage.Vos.size,
                "E3 · блок ${index + 1}/${blocks.size} · $size → ${block.size} байт")
            vosCommand(0xe3, shortBytes(index) + intBytes(size) + block)
            confirmed++
        }
        report("Загрузка VOS", 100, "E6 · установка VOS")
        vosCommand(0xe6, intBytes(V10Stage.Vos.size))
        pause(600)
    }

    private suspend fun vosCommand(code: Int, payload: ByteArray) {
        commandName = "0x%02X".format(code)
        val header = byteArrayOf(code.toByte())
        send(byteArrayOf(2) + header + shortBytes(payload.size), payload)
        expect(6)
        repeat(310) {
            val reply = response(header)
            if (code == 0xe3 && reply.isEmpty()) {
                control(6)
                return
            }
            check(reply.size == 2 && reply[0] in 1..3 && reply[1] in 0..100) {
                "Команда %02X, ответ $reply.".format(code)
            }
            control(6)
            // VM20 reports separate 0..100 counters before and after the file transfer.
            val operation = when (reply[0]) {
                1 -> "Подготовка памяти VOS"
                2 -> "Стирание VOS"
                else -> "Запись во внутреннюю Flash"
            }
            report(operation, reply[1], "%02X · %s · %d%%".format(code, operation, reply[1]))
            if (code == 0xe6 && reply == listOf(3, 100)) return
        }
        error("VOS не подтвердила завершение операции.")
    }

    private fun intBytes(value: Int) = ByteBuffer.allocate(4).putInt(value).array()
    private fun shortBytes(value: Int) = ByteBuffer.allocate(2).putShort(value.toShort()).array()
}
