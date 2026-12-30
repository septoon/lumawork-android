package ru.lumastack.lumawork.domain.requests

import java.text.Normalizer
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import ru.lumastack.lumawork.domain.simpleone.SimpleOneRequest
import ru.lumastack.lumawork.domain.simpleone.parseSimpleOneDate

/** Inclusive calendar days, matching the Closed archive period on iOS. */
data class ClosedRequestsPeriod(val start: LocalDate, val end: LocalDate) {
    init { require(start <= end) }
    operator fun contains(date: LocalDate): Boolean = date >= start && date <= end

    companion object {
        fun between(first: LocalDate, second: LocalDate) =
            ClosedRequestsPeriod(minOf(first, second), maxOf(first, second))
    }
}

data class ClosedRequestsItem(
    val request: SimpleOneRequest,
    val date: LocalDateTime?,
    val timeText: String,
    val timeTitle: String,
    val typeText: String,
    val statusText: String,
    val searchText: String,
) {
    val day: LocalDate? get() = date?.toLocalDate()
    val dayKey: String get() = day?.toString() ?: timeText.ifBlank { "unknown" }
}

private val CLOSED_DIACRITICS = Regex("\\p{M}+")
private val CLOSED_WHITESPACE = Regex("[\\s\\p{Z}]+")

fun normalizedClosedRequestsText(value: String): String = Normalizer.normalize(
    value.trim().lowercase(Locale.ROOT), Normalizer.Form.NFD,
).replace(CLOSED_DIACRITICS, "").replace(CLOSED_WHITESPACE, " ")

fun SimpleOneRequest.closedTableValue(vararg titles: String): String {
    val keys = titles.map(::normalizedClosedRequestsText).toSet()
    return tableFields.entries.firstOrNull {
        normalizedClosedRequestsText(it.key) in keys && it.value.isNotBlank()
    }?.value?.trim().orEmpty()
}

fun isClosedReturnEquipment(rawType: String): Boolean {
    val type = normalizedClosedRequestsText(rawType)
    return type == "returnequip" || type == "return_equip" || type.contains("возврат")
}

fun closedRequestTypeTitle(raw: String): String = when (raw.trim().substringBefore(' ')) {
    "install" -> "Установка"
    "dismounting" -> "Демонтаж"
    "returnEquip", "return_equip" -> "Возврат ТО"
    "serviceStd" -> "Сервисная"
    "replacement" -> "Замена"
    else -> raw.trim()
}

fun SimpleOneRequest.closedRequestType(): String = requestType.ifBlank { closedTableValue("Тип заявки") }
fun SimpleOneRequest.closedTerminalId(): String = terminalId.ifBlank { closedTableValue("ID терминал", "ID терминала") }
fun SimpleOneRequest.closedCustomer(): String = customer.ifBlank { closedTableValue("Заказчик") }
fun SimpleOneRequest.closedAddress(): String = address.ifBlank {
    closedTableValue("Адрес установки терминала", "Адрес ТСП", "Адрес").ifBlank {
        if (description.contains("адрес", true) || additionalInformation.contains("адрес", true)) {
            val info = requestInformation(this)
            listOf("Адрес установки терминала", "Адрес ТСП", "Адрес")
                .firstNotNullOfOrNull { info[normalizedClientCommentScope(it)] }.orEmpty()
        } else ""
    }
}
fun SimpleOneRequest.closedClosureCode(): String = closureCode.ifBlank { closedTableValue("Код закрытия") }

fun SimpleOneRequest.closedStatusTitle(): String {
    val code = closedClosureCode()
    if (!isClosedReturnEquipment(closedRequestType()) && code.isNotBlank()) {
        return if (normalizedClosedRequestsText(code).startsWith("решено с выездом")) "Выполнена" else "Отказ"
    }
    val status = displayState.trim().ifBlank { closedTableValue("МК Статус", "Статус") }.ifBlank { stateRaw.trim() }
    return when (normalizedClosedRequestsText(status)) {
        "completed", "done" -> "Выполнена"
        "closed" -> "Закрыта"
        "rejected" -> "Отклонена"
        "cancelled", "canceled" -> "Отменена"
        "" -> "Нет данных"
        else -> status
    }
}

/** UTC API timestamps use the shared parser; XLSX display dates are already local. */
fun parseClosedRequestsDate(raw: String): LocalDateTime? {
    val value = raw.trim()
    if (value.isEmpty()) return null
    parseSimpleOneDate(value)?.let { return it }
    if (value.matches(EXCEL_SERIAL)) {
        val serial = value.toDoubleOrNull()?.takeIf { it.isFinite() && it in 1.0..2_958_465.0 }
        if (serial != null) return LocalDate.of(1899, 12, 30).atStartOfDay()
            .plusSeconds((serial * 86_400).toLong())
    }
    // iOS exports also accept a one-digit hour, e.g. 29.02.2024 9:05.
    CLOSED_HOUR_FORMATS.firstNotNullOfOrNull { formatter ->
        runCatching { LocalDateTime.parse(value, formatter) }.getOrNull()
    }?.takeIf { it.year > 1970 }?.let { return it }
    return CLOSED_DATE_FORMATS.firstNotNullOfOrNull { formatter ->
        runCatching { LocalDate.parse(value, formatter).atStartOfDay() }.getOrNull()
    }?.takeIf { it.year > 1970 }
}

private data class ClosedTime(val raw: String, val date: LocalDateTime, val registration: Boolean)

private fun SimpleOneRequest.closedTime(registration: Boolean): ClosedTime? {
    val direct = if (registration) sequenceOf(registeredAt) else sequenceOf(resolvedAt, completedAt, closedAt)
    val labels = if (registration) REGISTRATION_LABELS else COMPLETION_LABELS
    return (direct + labels.asSequence().map { closedTableValue(it) }).firstNotNullOfOrNull { raw ->
        parseClosedRequestsDate(raw)?.let { ClosedTime(raw, it, registration) }
    }
}

private val REGISTRATION_LABELS = listOf("Время создания в МК", "Время регистрации", "Регистрация")
private val COMPLETION_LABELS = listOf("Время решения", "Время выполнения", "Время \"Выполнена\"", "Выполнена", "Дата выполнения", "Дата закрытия в МК")

fun SimpleOneRequest.closedRegistrationTime(): String = closedTime(registration = true)?.raw.orEmpty()
fun SimpleOneRequest.closedCompletionTime(): String = closedTime(registration = false)?.raw.orEmpty()

private fun SimpleOneRequest.effectiveTime(type: String): ClosedTime? {
    val preferRegistration = isClosedReturnEquipment(type)
    return closedTime(preferRegistration) ?: closedTime(!preferRegistration)
}

fun SimpleOneRequest.closedEffectiveTime(): String = effectiveTime(closedRequestType())?.raw.orEmpty()

fun prepareClosedRequests(records: List<SimpleOneRequest>): List<ClosedRequestsItem> = records
    .distinctBy { it.id }
    .map { request ->
        val rawType = request.closedRequestType()
        val effective = request.effectiveTime(rawType)
        val rawTime = effective?.raw.orEmpty()
        val date = effective?.date
        val timeText = date?.format(CLOSED_TIME_FORMAT) ?: rawTime
        val type = closedRequestTypeTitle(rawType)
        val status = request.closedStatusTitle()
        val formattedDates = date?.let { parsed -> CLOSED_SEARCH_FORMATS.map { parsed.format(it) } }.orEmpty()
        ClosedRequestsItem(request, date, timeText,
            if (effective?.registration == false) "Выполнена" else "Время регистрации",
            type, status, normalizedClosedRequestsText(
                listOf(request.searchText, type, status, rawTime, timeText).plus(formattedDates).joinToString("\n"),
            ))
    }
    .sortedWith(compareByDescending<ClosedRequestsItem> { it.date ?: LocalDateTime.MIN }
        .thenByDescending { it.request.number })

fun defaultClosedRequestsPeriod(
    items: List<ClosedRequestsItem>, today: LocalDate = LocalDate.now(),
): ClosedRequestsPeriod? {
    val dates = items.mapNotNull { it.day }
    val yesterday = today.minusDays(1)
    if (dates.any { it >= yesterday && it <= today }) return ClosedRequestsPeriod(yesterday, today)
    val day = dates.filter { it <= today }.maxOrNull() ?: dates.filter { it > today }.minOrNull() ?: return null
    return ClosedRequestsPeriod(day, day)
}

fun queryClosedRequests(
    items: List<ClosedRequestsItem>, query: String, period: ClosedRequestsPeriod?,
): List<ClosedRequestsItem> {
    val normalized = normalizedClosedRequestsText(query)
    return items.filter { item ->
        // Searching deliberately covers the entire archive, including undated records.
        if (normalized.isNotEmpty()) item.searchText.contains(normalized)
        else period == null || item.day?.let { it in period } == true
    }
}

fun closedRequestsDayTitle(day: LocalDate?, fallback: String = "", today: LocalDate = LocalDate.now()): String = when (day) {
    null -> fallback.ifBlank { "Дата не указана" }
    today -> "Сегодня"
    today.minusDays(1) -> "Вчера"
    else -> day.format(DateTimeFormatter.ofPattern("d MMMM yyyy", CLOSED_RUSSIAN_LOCALE))
}

@kotlinx.serialization.Serializable
private data class Locality(
    val oktmo: String, val region: String, val name: String, val nameKey: String,
    val municipality: String, val adminCenter: String,
)

@kotlinx.serialization.Serializable
private data class LocalityDirectory(val localities: List<Locality>)

private val localitiesByName by lazy {
    val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
    val entries = LocalityDirectory::class.java.getResourceAsStream("/crimea-localities.json")
        ?.bufferedReader()?.use { json.decodeFromString<LocalityDirectory>(it.readText()).localities }.orEmpty()
    val index = mutableMapOf<String, MutableMap<String, Locality>>()
    for (entry in entries) {
        for (alias in listOf(entry.name, entry.nameKey)) {
            index.getOrPut(localityKey(alias)) { mutableMapOf() }[entry.oktmo] = entry
        }
    }
    index.mapValues { it.value.values.toList() }
}

private val ROUTE_CITIES = listOf("Алушта", "Ялта", "Севастополь", "Симферополь", "Джанкой")
private val localityPrefix = Regex("""^(?:(?:г|с|п|пгт|пос)\.\s*|(?:город|г|село|с|п|пгт|поселок|пос)\s+)""")
private val districtWords = Regex("""(?:^|\s)(?:муниципальный|городской|округ|район|р-н|г\.о\.|город-курорт|город)(?=\s|$)""")
private val postcode = Regex("""\d{6}""")
private val addressSpaces = Regex("""[\s\p{Z}]+""")
private fun localityKey(value: String) = value.lowercase().replace('ё', 'е')
private val districtMarker = Regex("""(?:^|\s)(округ|район|р-н|г\.о\.)(?:\s|$)""")
private fun district(value: String): String {
    val key = localityKey(value)
    return if (districtMarker.containsMatchIn(key)) key.replace(districtWords, "").trim() else key
}

fun normalizedClosedAddress(raw: String, forMap: Boolean = false): String {
    val parts = raw.split(',').map { it.trim().replace(addressSpaces, " ") }.filter(String::isNotEmpty)
    var region: String? = null
    var districtKey: String? = null
    var center: String? = null
    var result: String? = null
    var mapRegion: String? = null
    var tail = 0
    for ((i, part) in parts.withIndex()) {
        val component = localityKey(part)
        if (component.matches(postcode) || component == "россия" || component == "рф") continue
        val regionKey = component.replace(".", "").trim().replace(addressSpaces, " ")
        if (regionKey in listOf("республика крым", "крым", "респ крым", "крым респ")) {
            region = "крым"
            continue
        }
        val key = component.replace(localityPrefix, "")
        if (key == "севастополь") {
            region = key
            result = "Севастополь"
            tail = i + 1
            continue
        }
        if (component.startsWith("ул.") || component.startsWith("ул ") || component.startsWith("улица ")) break
        val area = district(component)
        if (area != component) {
            districtKey = area
            continue
        }
        // A district may also follow the settlement, before the street.
        val next = localityKey(parts.getOrNull(i + 1).orEmpty())
        val nextArea = district(next)
        val follows = nextArea != next && !next.startsWith("ул")
        val areaKey = if (follows) nextArea else districtKey
        // Only whole components in the locality prefix can match. Keep the remaining suffix intact.
        val entry = localitiesByName[key].orEmpty().singleOrNull {
            (region == null || localityKey(it.region) == region) &&
                (areaKey == null || district(it.municipality) == areaKey) &&
                (center == null || localityKey(it.adminCenter) == center)
        }
        val city = ROUTE_CITIES.firstOrNull { localityKey(it) == key }
        if (entry != null) {
            center = localityKey(entry.adminCenter)
            result = if (center == key) entry.name else entry.adminCenter + ", " + entry.name
            tail = i + if (follows) 2 else 1
            if (center != key) {
                mapRegion = entry.region
                break
            }
            if (entry.region == "Севастополь") mapRegion = entry.region
        } else if (localitiesByName[next].orEmpty().any { localityKey(it.adminCenter) == key }) {
            // The following settlement identifies an otherwise ambiguous administrative center.
            center = key
        } else if (city != null) {
            center = key
            result = city
            tail = i + 1
        } else break
    }
    if (result == null) return parts.joinToString(", ")
    val prefix = if (forMap) listOfNotNull(mapRegion, result) else listOf(result)
    return (prefix + parts.drop(tail)).joinToString(", ")
}

private val CLOSED_RUSSIAN_LOCALE = Locale.forLanguageTag("ru-RU")
private val EXCEL_SERIAL = Regex("\\d+(\\.\\d+)?")
private val CLOSED_HOUR_FORMATS = listOf("dd.MM.yyyy H:mm", "MM.dd.yyyy H:mm").map(DateTimeFormatter::ofPattern)
private val CLOSED_DATE_FORMATS = listOf("yyyy-MM-dd", "dd.MM.yyyy", "MM.dd.yyyy").map(DateTimeFormatter::ofPattern)
private val CLOSED_TIME_FORMAT = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm", CLOSED_RUSSIAN_LOCALE)
private val CLOSED_SEARCH_FORMATS = listOf("d MMMM", "d MMMM yyyy", "dd.MM.yy", "dd MM yyyy", "EEEE")
    .map { DateTimeFormatter.ofPattern(it, CLOSED_RUSSIAN_LOCALE) }

internal fun ambiguousMapLocality(name: String): Boolean =
    localitiesByName[localityKey(name)].orEmpty().size > 1
