package ru.lumastack.lumawork.domain.requests

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.serialization.Serializable
import ru.lumastack.lumawork.domain.simpleone.SimpleOneRequest

@Serializable
data class ClientPersonalComment(
    val id: String,
    val normalizedTIN: String = "",
    val displayTIN: String = "",
    val targets: List<ClientPersonalCommentTarget> = emptyList(),
    val terminalIDs: List<String> = emptyList(),
    val contactPerson: String = "",
    val phone: String = "",
    val email: String = "",
    val extraInfo: String? = null,
    val authorShortName: String? = null,
    val updatedAt: String = "",
)

@Serializable
data class ClientPersonalCommentTarget(val address: String) {
    val key: String get() = normalizedClientCommentScope(address)
    val displayText: String get() = address.trim().ifBlank { "Адрес не указан" }
}

data class ClientPersonalCommentTerminalOption(val terminalID: String, val address: String) {
    val key: String get() = normalizedClientCommentScope(terminalID)
    val displayText: String get() = listOf(terminalID, address.trim()).filter(String::isNotBlank).joinToString(" · ")
}

@Serializable
data class ClientPersonalCommentDraft(
    val serverID: String? = null,
    val sourceCommentID: String? = null,
    val tin: String = "",
    val targets: List<ClientPersonalCommentTarget> = emptyList(),
    val terminalIDs: List<String> = emptyList(),
    val contactPerson: String = "",
    val phone: String = "+7",
    val email: String = "",
    val extraInfo: String = "",
) {
    val normalizedTIN: String get() = normalizedClientCommentTIN(tin)
    val canSave: Boolean get() = normalizedTIN.isNotEmpty() &&
        (contactPerson.isNotBlank() || canonicalClientCommentPhone(phone).drop(2).isNotEmpty() ||
            email.isNotBlank() || extraInfo.isNotBlank())
    val targetKeys: Set<String> get() = targets.map { it.key }.toSet()

    fun addingTerminal(raw: String): ClientPersonalCommentDraft {
        val key = normalizedClientCommentScope(raw)
        return if (key.isEmpty() || terminalIDs.any { normalizedClientCommentScope(it) == key }) this
        else copy(terminalIDs = terminalIDs + raw.trim())
    }
}

fun normalizedClientCommentTIN(raw: String): String = raw.filter(Char::isDigit).takeIf { it.length == 10 || it.length == 12 }.orEmpty()

private val commentWhitespace = Regex("\\s+")
private val commentLocale = Locale.forLanguageTag("ru-RU")

fun normalizedClientCommentScope(raw: String): String = raw.trim().replace('ё', 'е').replace('Ё', 'Е')
    .lowercase(commentLocale).replace(commentWhitespace, " ")

fun canonicalClientCommentPhone(raw: String): String {
    var digits = raw.filter(Char::isDigit)
    digits = when {
        digits.length > 10 -> digits.takeLast(10)
        raw.trim().startsWith("+7") || digits.startsWith("7") || digits.startsWith("8") -> digits.drop(1)
        else -> digits
    }
    return "+7$digits"
}

fun displayClientCommentPhone(raw: String): String {
    val digits = raw.filter(Char::isDigit)
    if (digits.length != 10 && !(digits.length == 11 && digits.first() in "78")) return raw.trim()
    val national = digits.takeLast(10)
    return "+7 (${national.take(3)}) ${national.substring(3, 6)}-${national.substring(6, 8)}-${national.takeLast(2)}"
}

fun clientCommentPhoneForCopy(raw: String): String {
    val digits = raw.filter(Char::isDigit)
    if (digits.isEmpty()) return ""
    return when {
        raw.trim().startsWith("+") -> "+$digits"
        digits.length >= 11 && digits.startsWith("8") -> "+7${digits.drop(1)}"
        digits.length >= 11 && digits.startsWith("7") -> "+$digits"
        else -> "+7$digits"
    }
}

/** iOS priority: exact address within TIN, terminal within TIN, all addresses; terminal alone only without a valid TIN. */
class ClientPersonalCommentMatchingIndex(comments: List<ClientPersonalComment>) {
    private val byAddress = mutableMapOf<Pair<String, String>, ClientPersonalComment>()
    private val byTerminal = mutableMapOf<String, ClientPersonalComment>()
    private val byTin = mutableMapOf<String, ClientPersonalComment>()

    init {
        val newestFirst = comments.map { it to runCatching { Instant.parse(it.updatedAt) }.getOrDefault(Instant.MIN) }
            .sortedByDescending { it.second }
        for ((comment, _) in newestFirst) {
            val tin = normalizedClientCommentTIN(comment.normalizedTIN.ifBlank { comment.displayTIN })
            if (tin.isEmpty()) continue
            if (comment.targets.isEmpty()) byTin.putIfAbsent(tin, comment)
            for (target in comment.targets) {
                val key = target.key
                if (key.isNotEmpty()) byAddress.putIfAbsent(tin to key, comment)
            }
            // A terminal belongs to its newest comment across all TINs.
            for (terminal in comment.terminalIDs) {
                val key = normalizedClientCommentScope(terminal)
                if (key.isNotEmpty()) byTerminal.putIfAbsent(key, comment)
            }
        }
    }

    fun comment(tin: String, address: String = "", terminalId: String = ""): ClientPersonalComment? {
        val normalizedTIN = normalizedClientCommentTIN(tin)
        if (normalizedTIN.isNotEmpty() && address.isNotBlank()) {
            byAddress[normalizedTIN to normalizedClientCommentScope(address)]?.let { return it }
        }
        val terminal = byTerminal[normalizedClientCommentScope(terminalId)]
        if (normalizedTIN.isEmpty()) return terminal
        if (terminal != null && normalizedClientCommentTIN(terminal.normalizedTIN.ifBlank { terminal.displayTIN }) == normalizedTIN) {
            return terminal
        }
        return byTin[normalizedTIN]
    }
}

fun SimpleOneRequest.supportsClientPersonalComments(): Boolean = !isClosedReturnEquipment(closedRequestType())

fun SimpleOneRequest.clientCommentTIN(): String {
    for (label in listOf("ИНН ТСП", "ИНН", "ИНН клиента")) {
        normalizedClientCommentTIN(clientCommentField(label)).takeIf(String::isNotEmpty)?.let { return it }
    }
    val texts = listOf(description, additionalInformation, engineerComment)
    // Most archive rows have no TIN. Avoid parsing all detail labels just to discover that.
    if (texts.none { it.contains("ИНН", ignoreCase = true) }) return ""
    for (label in listOf("ИНН ТСП", "ИНН", "ИНН клиента")) {
        val pattern = Regex("(?:^|[\\n\\r;])\\s*${Regex.escape(label)}\\s*[:：=]\\s*([\\d \\-]+)", RegexOption.IGNORE_CASE)
        for (text in texts) for (match in pattern.findAll(text)) {
            normalizedClientCommentTIN(match.groupValues[1]).takeIf(String::isNotEmpty)?.let { return it }
        }
    }
    return normalizedClientCommentTIN(requestInformation(this)["инн тсп"].orEmpty())
}

private fun SimpleOneRequest.clientCommentField(vararg labels: String): String = labels.firstNotNullOfOrNull { label ->
    val key = normalizedClientCommentScope(label)
    tableFields.entries.firstOrNull { normalizedClientCommentScope(it.key) == key }?.value?.takeIf(String::isNotBlank)
}.orEmpty()

fun SimpleOneRequest.clientCommentAddress(): String = address.ifBlank { clientCommentField("Адрес установки терминала", "Адрес ТСП", "Адрес") }.trim()
fun SimpleOneRequest.clientCommentTerminalID(): String = terminalId.ifBlank { clientCommentField("ID терминал", "ID терминала", "ID терминала (TID)", "TID") }.trim()

/** Build once for an immutable request snapshot; each record's TIN is parsed once. */
class ClientPersonalCommentOptionsIndex(records: List<SimpleOneRequest>) {
    private val targetsByTIN = mutableMapOf<String, MutableList<ClientPersonalCommentTarget>>()
    private val terminalsByTIN = mutableMapOf<String, MutableList<ClientPersonalCommentTerminalOption>>()

    init {
        for (record in records) {
            if (!record.supportsClientPersonalComments()) continue
            val tin = record.clientCommentTIN()
            if (tin.isEmpty()) continue
            val address = record.clientCommentAddress()
            if (address.isNotBlank()) targetsByTIN.getOrPut(tin, ::mutableListOf).add(ClientPersonalCommentTarget(address))
            val terminal = record.clientCommentTerminalID()
            if (terminal.isNotBlank()) terminalsByTIN.getOrPut(tin, ::mutableListOf).add(ClientPersonalCommentTerminalOption(terminal, address))
        }
    }

    fun targets(tin: String, current: ClientPersonalCommentTarget? = null): List<ClientPersonalCommentTarget> =
        (listOfNotNull(current) + targetsByTIN[normalizedClientCommentTIN(tin)].orEmpty())
            .distinctBy { it.key }.sortedBy { normalizedClientCommentScope(it.displayText) }

    fun terminals(tin: String, currentID: String = "", currentAddress: String = ""): List<ClientPersonalCommentTerminalOption> =
        (listOf(ClientPersonalCommentTerminalOption(currentID.trim(), currentAddress)) + terminalsByTIN[normalizedClientCommentTIN(tin)].orEmpty())
            .filter { it.key.isNotEmpty() }.groupBy { it.key }.values
            .map { group -> group.firstOrNull { it.address.isNotBlank() } ?: group.first() }
            .sortedWith(compareBy<ClientPersonalCommentTerminalOption> { it.terminalID.toLongOrNull() ?: Long.MAX_VALUE }.thenBy { it.key })
}

fun clientCommentTargets(records: List<SimpleOneRequest>, tin: String, currentTarget: ClientPersonalCommentTarget? = null): List<ClientPersonalCommentTarget> {
    val normalized = normalizedClientCommentTIN(tin)
    val targets = if (normalized.isEmpty()) emptyList() else records.filter { it.supportsClientPersonalComments() && it.clientCommentTIN() == normalized }
        .mapNotNull { it.clientCommentAddress().takeIf(String::isNotBlank)?.let(::ClientPersonalCommentTarget) }
    return (listOfNotNull(currentTarget) + targets).distinctBy { it.key }.sortedBy { normalizedClientCommentScope(it.displayText) }
}

fun clientCommentTerminals(records: List<SimpleOneRequest>, tin: String, currentTerminalID: String = "", currentAddress: String = ""): List<ClientPersonalCommentTerminalOption> {
    val normalized = normalizedClientCommentTIN(tin)
    val options = if (normalized.isEmpty()) emptyList() else records.filter { it.clientCommentTIN() == normalized }
        .map { ClientPersonalCommentTerminalOption(it.clientCommentTerminalID(), it.clientCommentAddress()) }
    return (listOf(ClientPersonalCommentTerminalOption(currentTerminalID.trim(), currentAddress)) + options)
        .filter { it.key.isNotEmpty() }.groupBy { it.key }.values.map { group -> group.firstOrNull { it.address.isNotBlank() } ?: group.first() }
        .sortedWith(compareBy<ClientPersonalCommentTerminalOption> { it.terminalID.toLongOrNull() ?: Long.MAX_VALUE }.thenBy { it.key })
}

fun clientCommentEditorDraft(
    tin: String,
    existing: ClientPersonalComment?,
    currentTarget: ClientPersonalCommentTarget?,
    currentTerminalID: String,
    terminals: List<ClientPersonalCommentTerminalOption>,
    cachedDraft: ClientPersonalCommentDraft?,
): ClientPersonalCommentDraft {
    val normalized = normalizedClientCommentTIN(tin)
    if (cachedDraft != null && normalized.isNotEmpty() && cachedDraft.normalizedTIN == normalized &&
        cachedDraft.serverID == existing?.id && (existing != null || cachedDraft.targetKeys == setOfNotNull(currentTarget?.key))) return cachedDraft
    if (existing != null) {
        var draft = ClientPersonalCommentDraft(existing.id, tin = existing.displayTIN.ifBlank { tin }, targets = existing.targets,
            terminalIDs = existing.terminalIDs, contactPerson = existing.contactPerson, phone = canonicalClientCommentPhone(existing.phone),
            email = existing.email, extraInfo = existing.extraInfo.orEmpty())
        if (currentTarget != null && existing.targets.any { it.key == currentTarget.key }) draft = draft.addingTerminal(currentTerminalID)
        return draft
    }
    val ids = if (currentTarget == null) emptyList() else terminals.filter { normalizedClientCommentScope(it.address) == currentTarget.key }.map { it.terminalID }
    return ClientPersonalCommentDraft(tin = tin.filter(Char::isDigit), targets = listOfNotNull(currentTarget), terminalIDs = ids)
        .let { if (it.terminalIDs.isEmpty()) it.addingTerminal(currentTerminalID) else it }
}

fun clientPersonalCommentRows(comment: ClientPersonalComment): List<Pair<String, String>> = listOf(
    "Контактное лицо" to comment.contactPerson,
    "Телефон" to displayClientCommentPhone(comment.phone),
    "Почта" to comment.email,
    "Дополнительно" to comment.extraInfo.orEmpty(),
).filter { it.second.isNotBlank() }

fun clientPersonalCommentMetadata(comment: ClientPersonalComment): String {
    val date = runCatching { DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm").withZone(ZoneId.systemDefault()).format(Instant.parse(comment.updatedAt)) }.getOrDefault("")
    return listOfNotNull(comment.authorShortName?.trim()?.takeIf(String::isNotBlank), date.takeIf(String::isNotBlank)).joinToString(" • ")
}
