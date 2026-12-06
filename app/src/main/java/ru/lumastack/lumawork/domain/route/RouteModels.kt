package ru.lumastack.lumawork.domain.route

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import ru.lumastack.lumawork.domain.model.UserProfile
import ru.lumastack.lumawork.domain.simpleone.SimpleOneRequest
import ru.lumastack.lumawork.domain.simpleone.parseSimpleOneDate

@Serializable
enum class RouteStopStatus {
    @SerialName("pending")
    Pending,
    @SerialName("done")
    Done,
    @SerialName("declined")
    Declined,
}

@Serializable
data class RouteStop(
    val id: String,
    val address: String = "",
    val org: String = "",
    val tid: String = "",
    val reason: String = "",
    val status: RouteStopStatus = RouteStopStatus.Pending,
    val declineReason: String = "",
    val requestNumber: String = "",
)

@Serializable
enum class RouteWorkType(val title: String) {
    @SerialName("POS") Pos("POS"),
    @SerialName("ARM") Arm("АРМ");
    val wireValue: String get() = if (this == Pos) "POS" else "ARM"
    fun storageKey(date: String): String = if (this == Pos) date else "$date|ARM"
}

@Serializable
data class RouteDayRecord(
    val date: String,
    val stops: List<RouteStop>,
    val distanceKm: Int? = null,
    val periodStartOdometer: Int? = null,
    val reportedDistanceKm: Double? = null,
    val routeSummary: String? = null,
    val requestNumbersSummary: String? = null,
    val reportedPeriodStartOdometer: Int? = null,
    val fuelDate: String? = null,
    val fuelLiters: Double? = null,
    val fuelCostRub: Double? = null,
    val sent: Boolean = false,
    val workType: RouteWorkType = RouteWorkType.Pos,
    val queuedForSend: Boolean = false,
    val hasManualEndpointSelection: Boolean = false,
    val startEndpointKind: RouteEndpointKind? = null,
    val finishEndpointKind: RouteEndpointKind? = null,
)

/** Archive snapshots and editor drafts are separate: a server report wins for the same day/type. */
fun mergeRouteArchiveRecords(drafts: List<RouteDayRecord>, reports: List<RouteDayRecord>): List<RouteDayRecord> =
    (drafts + reports).associateBy { it.workType.storageKey(it.date) }.values.toList()

data class RouteSettings(
    val warehouseAddress: String,
    val homeAddress: String,
) {
    val startAddress: String
        get() = warehouseAddress.ifBlank { OFFICE_ADDRESS }

    val endAddress: String
        get() = warehouseAddress.ifBlank { OFFICE_ADDRESS }

    fun address(kind: RouteEndpointKind): String = when (kind) {
        RouteEndpointKind.Warehouse -> startAddress.trim()
        RouteEndpointKind.Home -> homeAddress.trim()
    }

    companion object {
        const val OFFICE_ADDRESS = ""

        fun from(profile: UserProfile?): RouteSettings = RouteSettings(
            warehouseAddress = profile?.routeWarehouseAddress.clean() ?: OFFICE_ADDRESS,
            homeAddress = profile?.routeHomeAddress.clean().orEmpty(),
        )
    }
}

@Serializable
enum class RouteEndpointKind(val title: String, val wireValue: String) {
    @SerialName("warehouse") Warehouse("Склад", "warehouse"),
    @SerialName("home") Home("Дом", "home");
}
enum class RouteEndpointRole(val title: String) { Start("Старт"), Finish("Финиш") }

fun RouteDayRecord.withEndpointKinds(settings: RouteSettings): RouteDayRecord {
    fun kindFor(stop: RouteStop?): RouteEndpointKind? {
        val address = normalizeRouteAddress(stop?.address.orEmpty()).takeIf(String::isNotBlank) ?: return null
        return RouteEndpointKind.entries.firstOrNull {
            address.equals(normalizeRouteAddress(settings.address(it)), ignoreCase = true)
        }
    }
    return copy(
        startEndpointKind = startEndpointKind ?: kindFor(stops.firstOrNull()),
        finishEndpointKind = finishEndpointKind ?: kindFor(stops.lastOrNull()),
    )
}

fun defaultRouteDay(date: String, settings: RouteSettings, workType: RouteWorkType = RouteWorkType.Pos,
    startKind: RouteEndpointKind = RouteEndpointKind.Warehouse): RouteDayRecord = RouteDayRecord(
    date = date,
    workType = workType,
    stops = listOf(
        RouteStop(
            id = "start-$date",
            address = settings.address(startKind).ifBlank { settings.startAddress },
            reason = "Подготовка оборудования",
            status = RouteStopStatus.Done,
        ),
        RouteStop(id = "middle-$date"),
        RouteStop(
            id = "finish-$date",
            address = settings.endAddress,
            reason = "Сдача оборудования",
            status = RouteStopStatus.Done,
        ),
    ),
)

fun RouteWorkType.exclusionKey(date: String): String = "$date|$wireValue"

fun Set<String>.excludesRoute(date: String, workType: RouteWorkType): Boolean =
    date in this || workType.exclusionKey(date) in this

fun Set<String>.restoringRoute(date: String, workType: RouteWorkType): Set<String> {
    val remaining = this - date - workType.exclusionKey(date)
    return if (date in this) remaining + RouteWorkType.entries.filter { it != workType }.map { it.exclusionKey(date) } else remaining
}

fun previousRouteFinishKind(records: List<RouteDayRecord>, date: String, workType: RouteWorkType,
    settings: RouteSettings, excludedDates: Set<String> = emptySet()): RouteEndpointKind {
    val sameDay = records.lastOrNull { it.date == date && it.workType != workType && it.sent &&
        !excludedDates.excludesRoute(it.date, it.workType) }
    val previous = sameDay ?: records.filter { it.date < date && !excludedDates.excludesRoute(it.date, it.workType) &&
        (it.hasWorkData() || it.sent || it.distanceKm != null) }
        .maxWithOrNull(compareBy<RouteDayRecord> { it.date }.thenBy { it.workType == workType })
    previous?.finishEndpointKind?.let { return it }
    val finish = previous?.stops?.lastOrNull()?.address?.trim().orEmpty()
    return if (settings.homeAddress.isNotBlank() && finish.equals(settings.homeAddress.trim(), ignoreCase = true))
        RouteEndpointKind.Home else RouteEndpointKind.Warehouse
}

fun normalizeRouteDay(
    record: RouteDayRecord,
    date: String,
    settings: RouteSettings,
): RouteDayRecord {
    val base = defaultRouteDay(date, settings)
    val hydrated = when {
        record.stops.isEmpty() -> base.stops
        record.stops.size == 1 -> base.stops
        else -> record.stops
    }.mapIndexed { index, stop ->
        when (index) {
            0 -> stop.copy(
                id = stop.id.ifBlank { base.stops.first().id },
                reason = stop.reason.ifBlank { base.stops.first().reason },
                status = RouteStopStatus.Done,
            )
            record.stops.lastIndex -> stop.copy(
                id = stop.id.ifBlank { base.stops.last().id },
                reason = stop.reason.ifBlank { base.stops.last().reason },
                status = RouteStopStatus.Done,
            )
            else -> stop.copy(id = stop.id.ifBlank { "stop-$date-$index" })
        }
    }

    return record.copy(date = date, stops = hydrated)
}

fun RouteDayRecord.hasWorkData(): Boolean {
    if (stops.size < 3) return false
    return stops.subList(1, stops.lastIndex).any { stop ->
        stop.address.isNotBlank() || stop.requestNumber.isNotBlank()
    }
}

data class ActiveRequestsImportResult(
    val record: RouteDayRecord,
    val addedCount: Int,
    val message: String,
    val isError: Boolean = false,
)

fun importActiveRequests(
    record: RouteDayRecord,
    requests: List<SimpleOneRequest>,
): ActiveRequestsImportResult {
    val importable = requests.filter { it.address.isNotBlank() }
    if (importable.isEmpty()) {
        return ActiveRequestsImportResult(
            record,
            0,
            "В активных заявках нет адресов для импорта.",
            isError = true,
        )
    }
    if (record.stops.size < 2) {
        return ActiveRequestsImportResult(
            record,
            0,
            "Не удалось подготовить маршрут для импорта.",
            isError = true,
        )
    }

    val knownNumbers = record.stops.map { it.requestNumber.trim() }
        .filter(String::isNotEmpty)
        .toMutableSet()
    val imported = importable.mapNotNull { request ->
        val number = request.displayNumber.trim()
        if (number.isNotEmpty() && !knownNumbers.add(number)) return@mapNotNull null
        RouteStop(
            id = "simpleone-${request.id}",
            address = normalizeRouteAddress(request.address),
            org = request.customer.trim(),
            tid = request.terminalId.trim(),
            reason = request.shortDescription.trim(),
            status = RouteStopStatus.Pending,
            requestNumber = number,
        )
    }
    if (imported.isEmpty()) {
        return ActiveRequestsImportResult(
            record,
            0,
            "Все активные заявки уже добавлены в маршрут.",
        )
    }

    val currentMiddle = record.stops.drop(1).dropLast(1).filter { stop ->
        stop.address.isNotBlank() || stop.requestNumber.isNotBlank() || stop.reason.isNotBlank()
    }
    val updated = record.copy(
        stops = listOf(record.stops.first()) + currentMiddle + imported + record.stops.last(),
        distanceKm = null,
        sent = false,
    )
    return ActiveRequestsImportResult(
        record = updated,
        addedCount = imported.size,
        message = "Добавлено ${imported.size} точек из активных заявок.",
    )
}

fun normalizeRouteAddress(value: String): String {
    val trimmed = value.trim()
    val cityIndex = ROUTE_CITIES.map { city -> trimmed.indexOf(city, ignoreCase = true) }
        .filter { it >= 0 }
        .minOrNull()
    val fromCity = cityIndex?.let(trimmed::substring) ?: trimmed
    return fromCity.replace(ROUTE_COMMA_SPACING, ", ").trim()
}

private fun String?.clean(): String? = this?.trim()?.ifBlank { null }

private val ROUTE_CITIES = listOf("Алушта", "Ялта", "Севастополь", "Симферополь", "Джанкой")
private val ROUTE_COMMA_SPACING = Regex("\\s*,\\s*")

fun makeYandexRouteUrl(addresses: List<String>): String? {
    val points = addresses.map { it.trim().replace(ROUTE_COMMA_SPACING, ", ") }.filter(String::isNotBlank)
        .map { address -> if (ROUTE_CITIES.any { address.contains(it, ignoreCase = true) } || hasRouteCity(address)) address else "Алушта, $address" }
    if (points.size < 2) return null
    fun encode(value: String) = java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20")
    return "https://yandex.ru/maps/?rtext=${encode(points.joinToString("~"))}&rtt=auto&routes%5Bavoid%5D=unpaved%2Cpoor_condition"
}

private fun hasRouteCity(address: String): Boolean {
    val first = address.substringBefore(',').trim()
    return ',' in address && first.matches(Regex("[\\p{L} .'-]+")) &&
        !first.contains(Regex("(?i)(?:^|\\s)(?:ул\\.?|улица|проспект|пр-кт|пр-т|переулок|пер\\.?|шоссе|набережная|наб\\.?|площадь|пл\\.?)(?:\\s|$)"))
}

fun closedRouteTemplate(requests: List<SimpleOneRequest>, date: String, warehouse: String): List<SimpleOneRequest> {
    fun identity(address: String) = normalizeRouteAddress(address).lowercase(java.util.Locale.forLanguageTag("ru"))
        .replace('ё', 'е').filter(Char::isLetterOrDigit)
    fun isReturn(request: SimpleOneRequest): Boolean {
        val type = request.requestType.trim().lowercase()
        return type == "returnequip" || type == "return_equip" || type.contains("возврат")
    }
    val sorted = requests.mapNotNull { request ->
        val dates = if (isReturn(request)) listOf(request.registeredAt, request.closedAt) else listOf(request.closedAt)
        val closed = dates.mapNotNull(::parseSimpleOneDate)
            .firstOrNull { it.toLocalDate().toString() == date } ?: return@mapNotNull null
        val address = if (isReturn(request)) warehouse else normalizeRouteAddress(request.address)
        if (address.isBlank()) return@mapNotNull null
        request.copy(address = address) to closed
    }.sortedWith(compareBy({ it.second }, { it.first.number }))
    val result = mutableListOf<SimpleOneRequest>()
    sorted.forEach { (request, _) -> if (result.lastOrNull()?.let { identity(it.address) } != identity(request.address)) result += request }
    val warehouseKey = identity(warehouse)
    if (warehouseKey.isNotBlank()) {
        while (result.firstOrNull()?.let { identity(it.address) } == warehouseKey) result.removeAt(0)
        while (result.lastOrNull()?.let { identity(it.address) } == warehouseKey) result.removeAt(result.lastIndex)
    }
    return result
}
