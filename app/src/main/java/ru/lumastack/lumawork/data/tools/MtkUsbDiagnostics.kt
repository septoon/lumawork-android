package ru.lumastack.lumawork.data.tools

/** One transfer thread. Never persist or enumerate devices from the USB hot path. */
internal class MtkUsbDiagnostics {
    private var start = System.nanoTime()
    private var baseline = 0L
    private var sent = 0L
    private var received = 0L
    private var writes = 0
    private var reads = 0
    private var partial = 0
    private var empty = 0
    private var slow = 0
    private var maxIn = 0L
    private var maxOut = 0L
    private var busy = 0L
    private class Transfer {
        var input = false
        var count = 0
        var result = Int.MIN_VALUE
        var timeout = 0
        var ms = 0L
        override fun toString() = "${if (input) "IN" else "OUT"} $count→${if (result == Int.MIN_VALUE) "исключение" else result.toString()} Б, $ms/$timeout мс"
    }
    private val recent = Array(8) { Transfer() }
    private var calls = 0
    var stage = "CDC"
    var block = 0L
    var payload = 0L
    var sendingImage = false
    private var maxAck = 0L
    private var maxAckOffset = 0L
    private var worstBlock = 0L
    private var worstOffset = 0L

    fun record(input: Boolean, count: Int, result: Int, timeout: Int, nanos: Long) {
        busy += nanos
        val ms = nanos / 1_000_000
        if (ms >= 100) slow++
        if (input) {
            reads++
            maxIn = maxOf(maxIn, ms)
            if (result == 0) empty++
            if (result > 0) received += result
        } else {
            writes++
            maxOut = maxOf(maxOut, ms)
            if (result in 1..count) {
                if (result < count) partial++
                sent += result
                if (sendingImage) payload += result
            }
        }
        val call = recent[calls++ % recent.size]
        call.input = input
        call.count = count
        call.result = result
        call.timeout = timeout
        call.ms = ms
    }

    fun confirmed(nanos: Long, ackNanos: Long) {
        if (ackNanos > maxAck) {
            maxAck = ackNanos
            maxAckOffset = block
        }
        if (nanos > worstBlock) {
            worstBlock = nanos
            worstOffset = block
        }
    }

    fun failure(): String = "$stage, начало блока=$block Б, передано данных блока=$payload Б; " +
        "последние USB (запрос→результат, время/лимит): ${(maxOf(0, calls - recent.size) until calls).joinToString(" | ") { recent[it % recent.size].toString() }}"

    fun sample(label: String, bytes: Long, force: Boolean): String? {
        val now = System.nanoTime()
        val elapsed = now - start
        val delta = bytes - baseline
        if (!force && (elapsed < 5_000_000_000L || delta < 16L * 1024 * 1024)) return null
        val speed = if (delta > 0) " прогресс=$bytes Б, ${delta * 1_000_000_000 / maxOf(1L, elapsed) / 1024} КиБ/с," else ""
        val blocks = if (worstBlock > 0) {
            ", макс ожидание ACK=${maxAck / 1_000_000} мс от $maxAckOffset Б, блок с ACK=${worstBlock / 1_000_000} мс от $worstOffset Б"
        } else ""
        val result = "$label · ${elapsed / 1_000_000} мс,$speed USB OUT=$sent Б/$writes выз., IN=$received Б/$reads выз., " +
            "в USB ${busy / 1_000_000} мс, макс OUT/IN=$maxOut/$maxIn мс, ≥100 мс=$slow, частичных OUT=$partial, пустых IN=$empty$blocks"
        start = now
        baseline = if (force) 0 else bytes
        sent = 0
        received = 0
        writes = 0
        reads = 0
        slow = 0
        partial = 0
        empty = 0
        maxIn = 0
        maxOut = 0
        busy = 0
        maxAck = 0
        maxAckOffset = 0
        worstBlock = 0
        worstOffset = 0
        return result
    }

    fun beginStage(name: String) {
        baseline = 0
        block = 0
        payload = 0
        stage = name
    }
}
