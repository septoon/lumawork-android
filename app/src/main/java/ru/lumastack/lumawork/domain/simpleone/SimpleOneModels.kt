package ru.lumastack.lumawork.domain.simpleone

import ru.lumastack.lumawork.domain.requests.closedAddress
import ru.lumastack.lumawork.domain.requests.normalizedClosedAddress
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.Duration
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlinx.serialization.Serializable

@Serializable
data class SimpleOneUser(
    val sysId: String,
    val username: String,
    val firstName: String,
    val lastName: String,
) {
    val displayName: String
        get() = listOf(firstName, lastName).map(String::trim).filter(String::isNotEmpty).joinToString(" ")
}

@Serializable
enum class SimpleOneRequestSource {
    Active,
    Closed,
}

@Serializable
data class SimpleOneRequest(
    val sysId: String,
    val number: String,
    val source: SimpleOneRequestSource = SimpleOneRequestSource.Active,
    val incomingNumber: String = "",
    val registeredAt: String = "",
    val waitingReason: String = "",
    val state: String = "",
    val stateRaw: String = "",
    val multicardState: String = "",
    val shortDescription: String = "",
    val assignmentGroup: String = "",
    val initiator: String = "",
    val priority: String = "",
    val clientServiceParent: String = "",
    val clientService: String = "",
    val requestType: String = "",
    val address: String = "",
    val customer: String = "",
    val deadline: String = "",
    val resolvedAt: String = "",
    val completedAt: String = "",
    val closedAt: String = "",
    val assignedUser: String = "",
    val assignedUserId: String = "",
    val terminalModel: String = "",
    val terminalId: String = "",
    val contactPerson: String = "",
    val contactPhone: String = "",
    val engineerComment: String = "",
    val closureCode: String = "",
    val resolution: String = "",
    val additionalInformation: String = "",
    val description: String = "",
    val installedFiscalStorageSerialNumber: String = "",
    val ofdTariffActivationCode: String = "",
    val usedSimCard: String = "",
    val tableFields: Map<String, String> = emptyMap(),
    val sysUpdatedAt: String = "",
    val rankingDates: ru.lumastack.lumawork.domain.analytics.RankingDates? = null,
) {
    val id: String
        get() = sysId.ifBlank { number }

    val displayNumber: String
        get() = incomingNumber.ifBlank { number }

    val displayState: String
        get() = multicardState.ifBlank { state }

    val searchText: String
        get() = listOf(
            number,
            incomingNumber,
            registeredAt,
            waitingReason,
            state,
            stateRaw,
            multicardState,
            shortDescription,
            assignmentGroup,
            initiator,
            priority,
            clientServiceParent,
            clientService,
            requestType,
            normalizedClosedAddress(closedAddress()),
            customer,
            deadline,
            resolvedAt,
            completedAt,
            closedAt,
            assignedUser,
            terminalModel,
            terminalId,
            contactPerson,
            contactPhone,
            engineerComment,
            closureCode,
            resolution,
            additionalInformation,
            description,
            installedFiscalStorageSerialNumber,
            ofdTariffActivationCode,
            usedSimCard,
        ).plus(tableFields.flatMap { listOf(it.key, it.value) })
            .joinToString("\n")
            .normalizedSimpleOneText()

    fun deadlineDateTime(): LocalDateTime? = parseSimpleOneDate(deadline)

    fun registeredDateTime(): LocalDateTime? = parseSimpleOneDate(registeredAt)

    fun resolvedDateTime(): LocalDateTime? = parseSimpleOneDate(resolvedAt.ifBlank { closedAt })

    fun isOverdue(now: LocalDateTime = LocalDateTime.now()): Boolean =
        source == SimpleOneRequestSource.Active && deadlineDateTime()?.isBefore(now) == true

    fun isDueToday(today: LocalDate = LocalDate.now()): Boolean =
        deadlineDateTime()?.toLocalDate() == today

    fun slaStatusText(now: LocalDateTime = LocalDateTime.now()): String? {
        val deadline = deadlineDateTime() ?: return null
        return formatSlaStatus(Duration.between(now, deadline))
    }
}

private val SLA_DAY = Duration.ofDays(1)

internal fun formatSlaStatus(remaining: Duration): String {
    val prefix = if (remaining.isNegative) "Просрочено на" else "Осталось"
    val absolute = remaining.abs()
    val hours = absolute.toHours()
    val minutes = absolute.toMinutes() % 60
    return when {
        absolute > SLA_DAY -> "$prefix ${hours / 24} дн. ${hours % 24} ч."
        hours > 0 -> "$prefix $hours ч. $minutes мин."
        else -> "$prefix ${minutes.coerceAtLeast(1)} мин."
    }
}

@Serializable
data class SimpleOneSnapshot(
    val currentUser: SimpleOneUser? = null,
    val activeRequests: List<SimpleOneRequest> = emptyList(),
    val updatedAtEpochMillis: Long? = null,
    val sessionFingerprint: String = "",
)

@Serializable
data class ClosedSimpleOneArchive(
    val requests: List<SimpleOneRequest> = emptyList(),
    val updatedAtEpochMillis: Long? = null,
    val isComplete: Boolean = false,
    val source: ClosedArchiveSource = ClosedArchiveSource.ListApi,
    val queryRevision: Int? = null,
    val syncUpdatedAt: String? = null,
    val syncUserId: String? = null,
    val monthlyCursor: ClosedRequestsSyncCursor? = null,
    val wideCursor: ClosedRequestsSyncCursor? = null,
    val syncRecords: Map<String, ClosedRequestsSyncRecord> = emptyMap(),
    val syncRevision: Int? = null,
    val lastWideSyncAtEpochMillis: Long? = null,
    val hasPendingSync: Boolean = false,
) {
    val isReady: Boolean get() = isComplete && queryRevision == 2
}

enum class ClosedRequestsSyncScope { Monthly, All }

@Serializable
data class ClosedRequestsSyncCursor(val updatedAt: String, val sysId: String) : Comparable<ClosedRequestsSyncCursor> {
    override fun compareTo(other: ClosedRequestsSyncCursor): Int =
        compareValuesBy(this, other, ClosedRequestsSyncCursor::updatedAt, ClosedRequestsSyncCursor::sysId)
}

@Serializable
data class ClosedRequestsSyncRecord(val number: String, val updatedAt: String, val excluded: Boolean = false)

data class ClosedRequestsSyncChange(
    val sysId: String, val number: String, val cursor: ClosedRequestsSyncCursor, val request: SimpleOneRequest?,
)

data class ClosedRequestsSyncBatch(
    val changes: List<ClosedRequestsSyncChange>, val cursor: ClosedRequestsSyncCursor?,
)

data class ClosedRequestsSyncProgress(
    val scannedCount: Int, val totalCount: Int?, val changes: List<ClosedRequestsSyncChange>,
)

@Serializable
enum class ClosedArchiveSource {
    Xlsx,
    ListApi,
}

enum class RequestsMode(val title: String) {
    Active("Активные"),
    Closed("Закрытые"),
}

enum class ActiveRequestsStatusFilter(val title: String) {
    All("Все"),
    Available("Доступные"),
    InProgress("В работе"),
    Waiting("В ожидании");

    fun contains(rawStatus: String): Boolean = this == All || this == category(rawStatus)

    companion object {
        internal fun category(rawStatus: String): ActiveRequestsStatusFilter = when (rawStatus.normalizedSimpleOneText()) {
            "работа в приложении" -> Available
            "в ожидании" -> Waiting
            else -> InProgress
        }
    }
}

enum class ActiveRequestsSortOrder(val title: String) {
    Deadline("По предельному сроку"),
    RegisteredAt("По регистрации"),
}

internal class ActiveRequestsIndex(requests: List<SimpleOneRequest>, sortOrder: ActiveRequestsSortOrder) {
    private class Entry(val request: SimpleOneRequest, order: ActiveRequestsSortOrder) {
        val status = ActiveRequestsStatusFilter.category(request.displayState)
        val date = when (order) {
            ActiveRequestsSortOrder.Deadline -> request.deadlineDateTime() ?: LocalDateTime.MAX
            ActiveRequestsSortOrder.RegisteredAt -> request.registeredDateTime() ?: LocalDateTime.MIN
        }
        val text by lazy { request.searchText }
    }

    private val entries = requests.map { Entry(it, sortOrder) }.let { rows ->
        when (sortOrder) {
            ActiveRequestsSortOrder.Deadline -> rows.sortedBy { it.date }
            ActiveRequestsSortOrder.RegisteredAt -> rows.sortedByDescending { it.date }
        }
    }

    class Result(val visible: List<SimpleOneRequest>, val counts: Map<ActiveRequestsStatusFilter, Int>)

    fun query(query: String, filter: ActiveRequestsStatusFilter): Result {
        val needle = query.normalizedSimpleOneText()
        val counts = ActiveRequestsStatusFilter.entries.associateWith { 0 }.toMutableMap()
        val visible = mutableListOf<SimpleOneRequest>()
        for (entry in entries) {
            if (needle.isNotEmpty() && !entry.text.contains(needle)) continue
            counts[ActiveRequestsStatusFilter.All] = counts.getValue(ActiveRequestsStatusFilter.All) + 1
            counts[entry.status] = counts.getValue(entry.status) + 1
            if (filter == ActiveRequestsStatusFilter.All || entry.status == filter) visible.add(entry.request)
        }
        return Result(visible, counts)
    }
}

fun filterActiveRequests(
    requests: List<SimpleOneRequest>,
    query: String,
    filter: ActiveRequestsStatusFilter,
    sortOrder: ActiveRequestsSortOrder,
): List<SimpleOneRequest> = ActiveRequestsIndex(requests, sortOrder).query(query, filter).visible

fun filterClosedRequests(requests: List<SimpleOneRequest>, query: String): List<SimpleOneRequest> {
    val normalizedQuery = query.normalizedSimpleOneText()
    return requests.asSequence()
        .filter { normalizedQuery.isEmpty() || it.searchText.contains(normalizedQuery) }
        .sortedByDescending { it.resolvedDateTime() ?: LocalDateTime.MIN }
        .toList()
}

private val simpleOneWhitespace = Regex("\\s+")

internal fun String.normalizedSimpleOneText(): String = trim()
    .replace('ё', 'е')
    .replace('Ё', 'Е')
    .lowercase()
    .replace(simpleOneWhitespace, " ")

fun parseSimpleOneDate(value: String): LocalDateTime? {
    val normalized = value.trim()
    if (normalized.isEmpty()) return null
    val parsed = SIMPLE_ONE_DATE_FORMATTERS.firstNotNullOfOrNull { formatter ->
        runCatching { LocalDateTime.parse(normalized, formatter) }.getOrNull()
    } ?: return null
    if (parsed.year <= 1970) return null
    // API values are UTC. SO/XLSX display values already contain local time.
    return if (normalized.getOrNull(4) == '-') {
        parsed.atOffset(ZoneOffset.UTC).atZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime()
    } else parsed
}

private val SIMPLE_ONE_DATE_FORMATTERS = listOf(
    "yyyy-MM-dd HH:mm:ss",
    "yyyy-MM-dd HH:mm",
    "dd.MM.yyyy HH:mm:ss",
    "dd.MM.yyyy HH:mm",
    "MM.dd.yyyy HH:mm:ss",
    "MM.dd.yyyy HH:mm",
).map(DateTimeFormatter::ofPattern)

fun SimpleOneSnapshot.updatedAtDateTime(zoneId: ZoneId = ZoneId.systemDefault()): LocalDateTime? =
    updatedAtEpochMillis?.let { java.time.Instant.ofEpochMilli(it).atZone(zoneId).toLocalDateTime() }

fun ClosedSimpleOneArchive.updatedAtDateTime(zoneId: ZoneId = ZoneId.systemDefault()): LocalDateTime? =
    updatedAtEpochMillis?.let { java.time.Instant.ofEpochMilli(it).atZone(zoneId).toLocalDateTime() }
