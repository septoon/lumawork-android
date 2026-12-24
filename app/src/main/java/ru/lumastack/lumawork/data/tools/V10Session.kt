package ru.lumastack.lumawork.data.tools

import java.nio.ByteBuffer
import java.time.LocalDateTime
import kotlinx.coroutines.delay

internal interface V10Wire {
    fun write(bytes: ByteArray)
    fun read(timeout: Int): ByteArray
}

private fun Byte.unsigned() = toInt() and 255
private fun ByteArray.checksum(): Byte {
    var xor = 0
    for (i in 1 until size) xor = xor xor this[i].unsigned()
    return xor.toByte()
}

internal class V10Session(
    private val wire: V10Wire,
    private val report: suspend (String, Int?) -> Unit,
    private val pause: suspend (Long) -> Unit = { delay(it) },
    private val now: () -> LocalDateTime = LocalDateTime::now,
) {
    private var buffer = byteArrayOf()
    private var cursor = 0
    private var sequence = 0

    private fun receive(timeout: Int = 5000): Int {
        if (cursor == buffer.size) {
            buffer = wire.read(timeout)
            cursor = 0
        }
        return if (buffer.isEmpty()) -1 else buffer[cursor++].unsigned()
    }

    private fun expect(value: Int, timeout: Int = 5000) {
        val actual = receive(timeout)
        check(actual >= 0) { "Тайм-аут USB ($timeout мс), ожидался %02X.".format(value) }
        check(actual == value) { "USB: получен %02X, ожидался %02X.".format(actual, value) }
    }

    private fun control(code: Int) = wire.write(byteArrayOf(code.toByte()))

    suspend fun install(stage: V10Stage, blocks: List<ByteArray>) {
        report("VM20 · запрос режима загрузчика", null)
        control(0x4f)
        pause(410)
        control(0x51)
        val first = receive(430)
        if (first == -1) {
            control(0x51)
            expect(0x52)
        } else check(first == 0x52) { "Неожиданный ответ VM20: %02X.".format(first) }
        pause(10)
        control(0x54)
        val mode = receive()
        check(mode >= 0) { "Нет ответа на запрос режима VM20." }
        val required = if (stage == V10Stage.Vos) 0x10 else 0x11
        report("Режим %02X · требуется %02X".format(mode, required), null)
        check(mode == required) { "Режим пинпада не соответствует этапу «${stage.title}». Проверьте экран V10." }
        pause(120)
        control(0x51)
        expect(0x52)
        pause(120)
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
            report("Подготовка памяти · ${reply[1]}%", null)
        }
        error("Нет подтверждения подготовки памяти.")
    }

    private suspend fun writeImage(stage: V10Stage, blocks: List<ByteArray>) {
        sequence = if (stage == V10Stage.Boot) 0 else 0x17
        val time = now()
        val clock = listOf(time.year % 100, time.monthValue, time.dayOfMonth, time.hour,
            time.minute, time.second, time.dayOfWeek.value % 7).map { ((it / 10) * 16 + it % 10).toByte() }
        command(0xa5, clock.toByteArray())
        report("Подготовка памяти · ${stage.size} байт", 0)
        command(if (stage == V10Stage.Boot) 0xa6 else 0xa7, intBytes(stage.size))
        blocks.forEachIndexed { index, block ->
            report("AB · блок ${index + 1}/${blocks.size} · ${block.size} байт", index * 100 / blocks.size)
            command(0xab, block)
        }
        report("AD · проверка записи пинпадом", 99)
        command(0xad)
        pause(1200)
        sequence++
        command(0x8f)
        pause(100)
    }

    private suspend fun writeVos(blocks: List<ByteArray>) {
        blocks.forEachIndexed { index, block ->
            val size = minOf(8192, V10Stage.Vos.size - index * 8192)
            report("E3 · блок ${index + 1}/${blocks.size} · $size → ${block.size} байт", index * 100 / blocks.size)
            vosCommand(0xe3, shortBytes(index) + intBytes(size) + block)
        }
        report("E6 · установка VOS", 99)
        vosCommand(0xe6, intBytes(V10Stage.Vos.size))
        pause(600)
    }

    private suspend fun vosCommand(code: Int, payload: ByteArray) {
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
            if (reply[1] % 10 == 0) report("VOS · операция ${reply[0]} · ${reply[1]}%", null)
            if (code == 0xe6 && reply == listOf(3, 100)) return
        }
        error("VOS не подтвердила завершение операции.")
    }

    private fun intBytes(value: Int) = ByteBuffer.allocate(4).putInt(value).array()
    private fun shortBytes(value: Int) = ByteBuffer.allocate(2).putShort(value.toShort()).array()
}
