package ru.lumastack.lumawork.data.tools

import java.io.ByteArrayOutputStream

/** VM20 resets its LZARI dictionary and adaptive frequency table at each 8 KiB VOS block. */
internal class V10Compression {
    private val output = ByteArrayOutputStream()
    private var pendingBits = 0
    private var byte = 0
    private var used = 0
    private var low = 0L
    private var high = 131072L

    private fun put(bit: Int) {
        byte = (byte shl 1) or bit
        if (++used == 8) {
            output.write(byte)
            byte = 0
            used = 0
        }
    }

    private fun emit(bit: Int) {
        put(bit)
        repeat(pendingBits) { put(1 - bit) }
        pendingBits = 0
    }

    private fun encode(index: Int, cumulative: IntArray) {
        val range = high - low
        high = low + range * cumulative[index] / cumulative[0]
        low += range * cumulative[index + 1] / cumulative[0]
        while (true) {
            val offset = when {
                high <= 65536 -> { emit(0); 0 }
                low >= 65536 -> { emit(1); 65536 }
                low >= 32768 && high <= 98304 -> { pendingBits++; 32768 }
                else -> return
            }
            low = (low - offset) * 2
            high = (high - offset) * 2
        }
    }

    // 256 literal bytes and run lengths 3..60. A block ends before rescaling is necessary.
    private val symbols = IntArray(314) { it }
    private val ranks = IntArray(314) { it }
    private val cumulative = IntArray(315) { 314 - it }

    private fun symbol(value: Int) {
        val rank = ranks[value]
        encode(rank, cumulative)
        val frequency = cumulative[rank] - cumulative[rank + 1]
        var first = rank
        while (first > 0 && cumulative[first - 1] - cumulative[first] == frequency) first--
        ranks[symbols[first]] = rank
        symbols[rank] = symbols[first]
        symbols[first] = value
        ranks[value] = first
        for (i in 0..first) cumulative[i]++
    }

    fun compress(block: ByteArray): ByteArray {
        require(block.size in 1..8192)
        val dictionary = Dictionary(block)
        var offset = 0
        while (offset < block.size) {
            val length = minOf(dictionary.length, block.size - offset)
            if (length < 3) {
                symbol(block[offset].toInt() and 255)
                offset++
                dictionary.advance()
            } else {
                symbol(length + 253)
                encode(dictionary.distance - 1, positions)
                offset += length
                repeat(length) { dictionary.advance() }
            }
        }
        pendingBits++
        emit(if (low < 32768) 0 else 1)
        if (used != 0) output.write(byte shl (8 - used))
        return output.toByteArray()
    }

    private companion object {
        const val WINDOW = 4096
        const val LOOKAHEAD = 60
        val positions = IntArray(WINDOW + 1).apply {
            for (i in WINDOW downTo 1) this[i - 1] = this[i] + 10000 / (200 + i)
        }
    }

    /** Ordered suffixes in the sliding window. Search order determines ties on the wire. */
    private class Dictionary(block: ByteArray) {
        private val data = ByteArray(WINDOW + block.size + LOOKAHEAD).apply {
            fill(32, 0, WINDOW)
            block.copyInto(this, WINDOW)
            // At EOF the circular lookahead retains the previous window.
            for (i in WINDOW + block.size until size) this[i] = this[i - WINDOW]
        }
        private val left = IntArray(data.size)
        private val right = IntArray(data.size + 256)
        private val parent = IntArray(data.size)
        private var cursor = WINDOW
        var length = 0
        var distance = 0

        init {
            for (i in 1..LOOKAHEAD) insert(cursor - i)
            insert(cursor)
        }

        fun advance() {
            remove(cursor - WINDOW + LOOKAHEAD)
            insert(++cursor)
        }

        private fun replace(node: Int, other: Int) {
            val owner = parent[node]
            if (right[owner] == node) right[owner] = other else left[owner] = other
            parent[other] = owner
            parent[node] = 0
        }

        private fun remove(node: Int) {
            if (parent[node] == 0) return
            when {
                right[node] == 0 -> replace(node, left[node])
                left[node] == 0 -> replace(node, right[node])
                else -> {
                    var previous = left[node]
                    while (right[previous] != 0) previous = right[previous]
                    if (previous != left[node]) {
                        replace(previous, left[previous])
                        left[previous] = left[node]
                        parent[left[node]] = previous
                    }
                    right[previous] = right[node]
                    parent[right[node]] = previous
                    replace(node, previous)
                }
            }
        }

        private fun insert(node: Int) {
            var owner = data.size + (data[node].toInt() and 255)
            var greater = true
            length = 0
            while (true) {
                val branch = if (greater) right else left
                val previous = branch[owner]
                if (previous == 0) {
                    branch[owner] = node
                    parent[node] = owner
                    return
                }
                var count = 1
                while (count < LOOKAHEAD && data[node + count] == data[previous + count]) count++
                if (count > length || count == length && node - previous < distance) {
                    length = count
                    distance = node - previous
                }
                if (count == LOOKAHEAD) {
                    left[node] = left[previous]
                    right[node] = right[previous]
                    parent[left[node]] = node
                    parent[right[node]] = node
                    replace(previous, node)
                    return
                }
                greater = (data[node + count].toInt() and 255) > (data[previous + count].toInt() and 255)
                owner = previous
            }
        }
    }
}
