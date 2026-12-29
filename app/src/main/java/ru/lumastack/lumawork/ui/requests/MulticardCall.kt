package ru.lumastack.lumawork.ui.requests

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal enum class CallRecipient(val digit: String) {
    Merchant("1"), Coordinator("2")
}

@Serializable
internal data class CallSettings(val version: Long, val config: Config) {
    @Serializable data class Config(val schema: Int, val routes: List<Route>)
    @Serializable data class Route(val type: String, val recipient: String, val blocks: List<Block>)
    @Serializable data class Block(
        val source: String, val value: String, val match: String, val mode: String,
        val prefix: String, val suffix: String, val symbol: String, val enabled: Boolean,
        val index: Int, val start: Int, val count: Int, val pad: Int, val pauses: Int,
    ) {
        fun valid(): Boolean =
            source in listOf("fixed","pause","tid","suts","number","model","pos","pin","recipient") &&
                mode in listOf("all","first","last","range") &&
                index in 1..32 && start in 1..64 && count in 1..64 && pad in 0..32 &&
                pauses in 1..5 && symbol in listOf(",",";") && match.matches(Regex("[A-Za-z0-9]{0,16}")) &&
                listOf(value, prefix, suffix).all { it.matches(Regex("[0-9]{0,16}")) } &&
                (!enabled || size() > 0)

        fun size(): Int {
            if (source == "pause") return pauses
            val available = when (source) {
                "fixed" -> value.length
                "recipient" -> 1
                else -> 64
            }
            val length = if (mode == "all") available else count
            val offset = if (mode == "range") start - 1 else 0
            if (length == 0 || length + offset > available) return 0
            return maxOf(length, pad) + prefix.length + suffix.length
        }

        fun render(fields: Map<String,String>): String? {
            if (source == "pause") return symbol.repeat(pauses)
            val raw = when (source) {
                "fixed" -> value
                "tid" -> fields["tid"].orEmpty().split(',').map { it.trim() }
                    .filter { it.uppercase().startsWith(match.uppercase()) }.getOrNull(index - 1) ?: return null
                else -> fields[source].orEmpty()
            }
            val digits = raw.filter { it in '0'..'9' }
            if (digits.length !in 1..64) return null
            val slice = when (mode) {
                "all" -> digits
                "first" -> digits.take(count)
                "last" -> digits.takeLast(count)
                else -> digits.drop(start - 1).take(count)
            }
            if (mode != "all" && slice.length != count) return null
            return prefix + slice.padStart(pad, '0') + suffix
        }
    }

    companion object {
        fun decode(text: String): CallSettings? = runCatching {
            require(text.length <= 512000)
            val result = Json.decodeFromString<CallSettings>(text)
            require(result.version >= 0 && result.config.schema == 1 && result.config.routes.size in 1..24)
            val keys = mutableSetOf<String>()
            for (route in result.config.routes) {
                require(route.type.matches(Regex("[*]|[A-Za-z0-9_-]{1,40}")))
                require(route.recipient in listOf("*","1","2") && keys.add(route.type + ":" + route.recipient))
                require(route.blocks.size in 3..32 && route.blocks.all { it.valid() })
                val active = route.blocks.filter { it.enabled }
                require(active.size >= 3)
                val line = active.first()
                require(line.source == "fixed" && line.value == "88007007321" && line.mode == "all" &&
                    line.prefix.isEmpty() && line.suffix.isEmpty() && line.pad == 0)
                require(active[1].source == "pause" && active.last().source != "pause" && active.sumOf { it.size() } <= 160)
            }
            require("*:*" in keys)
            result
        }.getOrNull()
    }

    fun number(type: String, digit: String, fields: Map<String,String>): String? {
        val keys = listOf(type to digit, type to "*", "*" to digit, "*" to "*")
        for ((kind, target) in keys) {
            val route = config.routes.firstOrNull { it.type == kind && it.recipient == target } ?: continue
            val input = fields + ("recipient" to digit)
            return buildString {
                for (block in route.blocks) if (block.enabled) append(block.render(input) ?: return null)
            }
        }
        return null
    }
}

internal fun multicardNumber(
    terminal: String, request: String, recipient: CallRecipient, type: String = "",
    fields: Map<String,String> = emptyMap(), settings: CallSettings? = null,
): String? {
    val number = request.trim()
    if (!number.matches(Regex("SUTSPROD-[0-9]{4,}"))) return null
    if (settings != null) return settings.number(type, recipient.digit, fields + mapOf("tid" to terminal, "suts" to number))
    val first = terminal.substringBefore(',').trim()
    if (!first.matches(Regex("[A-Za-z]*[0-9]{6,}"))) return null
    return "88007007321,9,${first.takeLast(6)},${number.takeLast(4)},${recipient.digit}"
}
