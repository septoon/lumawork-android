package ru.lumastack.lumawork.data.simpleone

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.Deferred
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import ru.lumastack.lumawork.domain.simpleone.*
import ru.lumastack.lumawork.domain.requests.normalizedClientCommentTIN

private val closedTinPattern = Regex("ИНН\\s*(?:ТСП|клиента)?\\s*[:：=]\\s*([0-9][0-9 \\t-]{8,20})", RegexOption.IGNORE_CASE)
private val closedTinBreaks = Regex("<br\\s*/?>", RegexOption.IGNORE_CASE)
private val closedTinTags = Regex("<[^>]+>")

/** The narrow iOS TIN extractor; avoids parsing every request detail label during bulk merge. */
internal fun resolvedClosedMerchantTIN(direct: String, information: String): String {
    normalizedClientCommentTIN(direct).takeIf(String::isNotBlank)?.let { return it }
    if (!information.contains("ИНН", ignoreCase = true)) return ""
    val plain = information.replace("\\r\\n", "\n").replace("\\n", "\n").replace("&#xA;", "\n")
        .replace(closedTinBreaks, "\n").replace(closedTinTags, "")
    return closedTinPattern.findAll(plain).map { normalizedClientCommentTIN(it.groupValues[1]) }
        .firstOrNull(String::isNotBlank).orEmpty()
}

internal fun closedMerchantTIN(request: SimpleOneRequest): String {
    for (label in listOf("ИНН ТСП", "ИНН", "ИНН клиента")) {
        normalizedClientCommentTIN(request.tableFields[label].orEmpty()).takeIf(String::isNotBlank)?.let { return it }
    }
    return resolvedClosedMerchantTIN("", request.description + "\n" + request.additionalInformation)
}

private fun String.isClosedPreview() = length in 497..503 && (endsWith("...") || endsWith("…"))
private fun String.needsExpansion() = length >= 500 || isClosedPreview()

internal fun SimpleOneRequest.needsClosedText() =
    description.needsExpansion() || engineerComment.needsExpansion() ||
        additionalInformation.needsExpansion() || resolution.needsExpansion()

internal fun SimpleOneRequest.hasClosedPreview() =
    description.isClosedPreview() || engineerComment.isClosedPreview() ||
        additionalInformation.isClosedPreview() || resolution.isClosedPreview()

/** Bounded incremental scan with authoritative cell fallback for incomplete list rows. */
internal class SimpleOneClosedSyncClient(
    private val origin: String,
    private val get: suspend (String) -> JsonObject,
    private val wideCondition: () -> String,
    private val monthlyCondition: (String) -> String,
) {
    private data class CompletedRow(val id: String, val cursor: ClosedRequestsSyncCursor, val change: ClosedRequestsSyncChange?)

    suspend fun head(userId: String, scope: ClosedRequestsSyncScope): ClosedRequestsSyncCursor? =
        page(userId, scope, 1, perPage = 1).first.firstOrNull()?.let { cursor(it, identity(it).first) }

    /** Reuse delta's readable-column/cell fallback for incomplete authoritative API/XLSX rows. */
    suspend fun completeForStatistics(request: SimpleOneRequest): SimpleOneRequest {
        if (request.sysId.isBlank()) throw SimpleOneFailure.InvalidResponse
        val row = completeRow(buildJsonObject { put("sys_id", request.sysId); put("number", request.number) }, request.sysId)
        val parsed = SimpleOneXlsxParser.recordFromExportRow(row) ?: throw SimpleOneFailure.Http(409,
            "Заявка изменилась во время выгрузки. Повторите обновление архива.")
        if (parsed.number != request.number) throw SimpleOneFailure.InvalidResponse
        val from = request.rankingDates
        val fetched = requireNotNull(parsed.rankingDates).copy(context = ru.lumastack.lumawork.domain.analytics.RankingDateContext.ApiUtc)
        fun normalized(raw: String?, context: ru.lumastack.lumawork.domain.analytics.RankingDateContext?): String? =
            if (raw == null || context == null) null else ru.lumastack.lumawork.domain.analytics.parseRankingDate(raw, context)
                ?.atZone(ru.lumastack.lumawork.domain.analytics.workStatisticsZone)?.toOffsetDateTime()?.toString()
        return parsed.copy(description = row["Информация"].orEmpty(),
            additionalInformation = row["Доп. информация"].orEmpty(), rankingDates = fetched.copy(
            completedAt = normalized(from?.completedAt, from?.context) ?: fetched.completedAt,
            resolvedAt = normalized(from?.resolvedAt, from?.context) ?: fetched.resolvedAt,
            closedAt = normalized(from?.closedAt, from?.context) ?: fetched.closedAt))
    }

    suspend fun changes(
        userId: String, scope: ClosedRequestsSyncScope, since: ClosedRequestsSyncCursor?,
        knownVersions: Map<String, String>, onProgress: suspend (ClosedRequestsSyncProgress) -> Unit,
    ): ClosedRequestsSyncBatch {
        if (since != null && closedSyncTimestamp(since.updatedAt) == null) throw SimpleOneFailure.InvalidResponse
        val started = System.nanoTime()
        val cursorCalls = AtomicInteger()
        val cursorNanos = AtomicLong()
        val completionCalls = AtomicInteger()
        val completionNanos = AtomicLong()
        val changes = linkedMapOf<String, ClosedRequestsSyncChange>()
        val scanKnownVersions = knownVersions.toMutableMap()
        var watermark = since
        repeat(3) {
            var pageNumber = 1
            var previous: ClosedRequestsSyncCursor? = null
            var anchor: ClosedRequestsSyncCursor? = null
            var reachedBoundary = false
            var changed = false
            val seen = mutableSetOf<String>()
            do {
                currentCoroutineContext().ensureActive()
                val (items, hasMore, totalCount) = page(userId, scope, pageNumber, since = since)
                val pageChanges = mutableListOf<ClosedRequestsSyncChange>()
                val before = seen.size
                // Fetch at most four rows ahead, but validate and apply in server order.
                // Results beyond the stopping boundary are speculative and never committed.
                coroutineScope {
                    val queued = mutableSetOf<String>()
                    val rows = items.filter { item ->
                        val id = item.field("sys_id")
                        // Validate malformed rows only when reached in order, just like cursor failures.
                        id.isBlank() || item.field("number").isBlank() || (id !in seen && queued.add(id))
                    }
                    val inFlight = ArrayDeque<Deferred<Result<CompletedRow>>>()
                    var scheduled = 0
                    fun schedule() {
                        if (scheduled >= rows.size) return
                        val item = rows[scheduled++]
                        inFlight.addLast(async {
                            try {
                                val (id, number) = identity(item)
                                val cursorStarted = System.nanoTime()
                                val version = cursor(item, id) { cursorCalls.incrementAndGet() }
                                cursorNanos.addAndGet(System.nanoTime() - cursorStarted)
                                val needsCompletion = (since == null || version.updatedAt >= since.updatedAt) &&
                                    scanKnownVersions[id]?.let { it >= version.updatedAt } != true
                                val change = if (needsCompletion) {
                                    val completionStarted = System.nanoTime()
                                    val row = completeRow(item, id)
                                    completionCalls.incrementAndGet()
                                    completionNanos.addAndGet(System.nanoTime() - completionStarted)
                                    val record = SimpleOneXlsxParser.recordFromExportRow(row)?.let { parsed ->
                                        parsed.copy(sysId = id, sysUpdatedAt = version.updatedAt,
                                            rankingDates = parsed.rankingDates?.copy(context = ru.lumastack.lumawork.domain.analytics.RankingDateContext.ApiUtc))
                                    }
                                    ClosedRequestsSyncChange(id, number, version, record)
                                } else null
                                Result.success(CompletedRow(id, version, change))
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (error: Exception) { Result.failure(error) }
                        })
                    }
                    repeat(minOf(4, rows.size)) { schedule() }
                    try {
                        while (inFlight.isNotEmpty()) {
                            val (id, version, change) = inFlight.removeFirst().await().getOrThrow()
                            seen.add(id)
                            if (seen.size > 100_000) throw SimpleOneFailure.InvalidResponse
                            if (previous?.let { version > it } == true) throw SimpleOneFailure.InvalidResponse
                            previous = version
                            if (anchor == null) anchor = version
                            if (since != null && version.updatedAt < since.updatedAt) {
                                reachedBoundary = true
                                break
                            }
                            if (change != null) {
                                if (changes[id]?.cursor?.let { it >= version } != true) {
                                    changes[id] = change
                                    pageChanges += change
                                }
                                changed = true
                            }
                            schedule()
                        }
                    } finally { inFlight.forEach { it.cancel() } }
                }
                pageChanges.forEach { scanKnownVersions[it.sysId] = it.cursor.updatedAt }
                onProgress(ClosedRequestsSyncProgress(seen.size, totalCount, pageChanges))
                if (!reachedBoundary && items.isNotEmpty() && seen.size == before) throw SimpleOneFailure.InvalidResponse
                if (reachedBoundary || !hasMore) break
                pageNumber++
            } while (true)
            val first = anchor
            if (first != null && (watermark == null || first > watermark)) watermark = first
            // iOS rechecks the head only if this scan actually observed changes.
            if (!changed || first == null || head(userId, scope)?.let { it > first } != true) {
                android.util.Log.i("SimpleOneSync", "scope=$scope changes=${changes.size} cursorCalls=${cursorCalls.get()} " +
                    "cursorMs=${cursorNanos.get() / 1_000_000} completionCalls=${completionCalls.get()} " +
                    "completionMs=${completionNanos.get() / 1_000_000} totalMs=${(System.nanoTime() - started) / 1_000_000}")
                return ClosedRequestsSyncBatch(changes.values.sortedByDescending { it.cursor }, watermark)
            }
        }
        throw SimpleOneFailure.Http(409, "Список закрытых заявок изменяется слишком быстро. Повторите синхронизацию.")
    }

    private suspend fun page(userId: String, scope: ClosedRequestsSyncScope, page: Int,
        since: ClosedRequestsSyncCursor? = null, perPage: Int = 20): Triple<List<JsonObject>, Boolean, Int?> {
        val condition = when (scope) {
            ClosedRequestsSyncScope.Monthly -> monthlyCondition(userId)
            ClosedRequestsSyncScope.All -> wideCondition()
        }
        // Keep the entire same-second cohort, including new rows below the saved sys_id.
        val incremental = since?.let { "($condition)^sys_updated_at>=${it.updatedAt}" } ?: condition
        val url = "$origin/list/itsm_request".toHttpUrl().newBuilder()
            .addQueryParameter("condition", "$incremental^ORDERBYDESCsys_updated_at^ORDERBYDESCsys_id")
            .addQueryParameter("columns", (listOf("sys_id", "sys_updated_at", "multicard_merchant_tin", "terminal_model",
                "completed_at", "completion_time", "multicard_completed_at") + columns.keys).joinToString(","))
            .addQueryParameter("page", page.toString()).addQueryParameter("per_page", perPage.toString()).build()
        val started = System.nanoTime()
        val response = get(url.toString())
        val items = simpleOneListItems(response) ?: throw SimpleOneFailure.InvalidResponse
        val total = simpleOneTotalCount(response)
        android.util.Log.i("SimpleOneSync", "scope=$scope page=$page rows=${items.size} total=$total listMs=${(System.nanoTime() - started) / 1_000_000}")
        return Triple(items, total?.let { page.toLong() * perPage < it } ?: (items.size == perPage), total)
    }

    private fun identity(item: JsonObject): Pair<String, String> {
        val id = item.field("sys_id")
        val number = item.field("number")
        if (id.isBlank() || number.isBlank()) throw SimpleOneFailure.InvalidResponse
        return id to number
    }

    private suspend fun cursor(item: JsonObject, id: String, onFallback: () -> Unit = {}): ClosedRequestsSyncCursor {
        val raw = item["sys_updated_at"]
        listVersion(raw)?.let { return ClosedRequestsSyncCursor(it, id) }
        onFallback()
        val value = cell("sys_updated_at", id)
        val version = closedSyncTimestamp(value) ?: throw SimpleOneFailure.InvalidResponse
        return ClosedRequestsSyncCursor(version, id)
    }

    private suspend fun cell(column: String, id: String): String {
        val url = origin.toHttpUrl().newBuilder().addPathSegment("list-cell-value").addPathSegment("itsm_request")
            .addPathSegment(column).addPathSegment(id).build()
        val data = get(url.toString())["data"] as? JsonObject ?: throw SimpleOneFailure.InvalidResponse
        if (!readable(data) || "value" !in data) throw SimpleOneFailure.InvalidResponse
        val value = fieldValue(data["value"], false)
        return if (value.isClosedPreview()) databaseValue(data["value"]).takeIf { it.length > value.length } ?: value else value
    }

    private suspend fun readDetail(id: String): JsonObject {
        val raw = simpleOneRecordItem(get("$origin/record/itsm_request/$id?open_first_rel_list=0"))
            ?: throw SimpleOneFailure.InvalidResponse
        val flat = flattenSimpleOneRecord(raw).toMutableMap()
        (raw["sections"] as? JsonArray)?.filterIsInstance<JsonObject>()?.forEach { section ->
            (section["elements"] as? JsonArray)?.filterIsInstance<JsonObject>()?.forEach { element ->
                if (element["read_access"] == JsonPrimitive(false)) {
                    listOf("sys_column_name", "system_name", "name").map { element.field(it) }
                        .filter(String::isNotBlank).forEach { flat[it] = buildJsonObject { put("read_access", false) } }
                }
            }
        }
        return JsonObject(flat)
    }

    // Both list recovery and deltas use the same cell fallback. At most one form per row.
    private suspend fun expandText(
        row: MutableMap<String, String>, id: String, existing: JsonObject?,
        fromList: (String) -> Boolean,
    ): JsonObject? {
        var detail = existing
        for ((column, title) in textColumns) {
            val value = row[title].orEmpty()
            if (!value.needsExpansion() || (!fromList(column) && !value.isClosedPreview())) continue
            fun formText(): String? = detail?.get(column)?.takeIf { readable(it) }
                ?.let { fieldValue(it, false) }?.takeIf { it.isNotBlank() && !it.isClosedPreview() }
            row[title] = formText() ?: try {
                cell(column, id).takeIf { it.isNotBlank() && !it.isClosedPreview() }
                    ?: throw SimpleOneFailure.Http(422, "SimpleOne вернул неполное поле «$title». Архив не изменён.")
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (unauthorized: SimpleOneFailure.Unauthorized) { throw unauthorized }
            catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                if (detail == null) detail = readDetail(id)
                formText() ?: throw error
            }
        }
        return detail
    }

    suspend fun completeText(request: SimpleOneRequest): SimpleOneRequest {
        if (request.sysId.isBlank()) throw SimpleOneFailure.InvalidResponse
        val row = mutableMapOf("Информация" to request.description, "Комментарий инженера" to request.engineerComment,
            "Доп. информация" to request.additionalInformation, "Решение" to request.resolution)
        expandText(row, request.sysId, null) { true }
        return request.copy(description = row.getValue("Информация"), engineerComment = row.getValue("Комментарий инженера"),
            additionalInformation = row.getValue("Доп. информация"), resolution = row.getValue("Решение"),
            tableFields = request.tableFields + row.filter { (key, value) -> value.isNotBlank() && key in request.tableFields })
    }

    private suspend fun completeRow(item: JsonObject, id: String): Map<String, String> {
        val row = linkedMapOf<String, String>("sys_id" to id)
        var detail: JsonObject? = null
        suspend fun details() = detail ?: readDetail(id).also { detail = it }
        for ((column, title) in columns) {
            var raw = item[column]
            if (!readable(raw)) {
                raw = details()[column]
                if (!readable(raw)) {
                    // A record form can omit a column even though its list-cell endpoint is readable.
                    raw = JsonPrimitive(try { cell(column, id) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (unauthorized: SimpleOneFailure.Unauthorized) { throw unauthorized }
                    catch (_: Exception) {
                        throw SimpleOneFailure.Http(422, "SimpleOne не вернул поле «$title». Сохранённый архив не изменён.")
                    })
                }
            }
            if (column in setOf("resolved_at", "multicard_closing_date")) {
                row["__workStatisticsUTC:$title"] = fieldValue(raw, false)
            }
            row[title] = when (column) {
                "state" -> databaseValue(raw)
                "assigned_user", "new_closure_code" -> fieldValue(raw, true)
                else -> fieldValue(raw, false)
            }
        }
        row["Модель терминала"] = item.field("terminal_model")
        detail = expandText(row, id, detail) { readable(item[it]) }
        var tin = resolvedClosedMerchantTIN(item.field("multicard_merchant_tin", "multicard_tsp_inn", "merchant_tin", "inn_tsp", "ИНН ТСП"),
            row["Информация"].orEmpty())
        if (tin.isBlank()) {
            val record = details()
            tin = resolvedClosedMerchantTIN(record.field("multicard_merchant_tin", "multicard_tsp_inn", "merchant_tin", "inn_tsp", "ИНН ТСП"),
                record.field("description"))
            if (row["Информация"].isNullOrBlank()) {
                record.field("description").takeUnless { it.isClosedPreview() }?.let { row["Информация"] = it }
            }
        }
        if (tin.isNotBlank()) row["ИНН ТСП"] = tin
        // Some API presets expose a separate execution field in addition to resolved_at.
        // Retain its higher priority; its UTC context is carried into the ranking adapter.
        for (column in listOf("completed_at", "completion_time", "multicard_completed_at")) {
            val raw = item[column] ?: detail?.get(column) ?: continue
            if (!readable(raw)) throw SimpleOneFailure.Http(422, "SimpleOne не вернул время выполнения. Повторите обновление архива.")
            val value = fieldValue(raw, false)
            if (value.isNotBlank()) {
                row["Выполнена"] = value
                row["__workStatisticsUTC:Выполнена"] = value
                break
            }
        }
        return row
    }

    companion object {
        private fun listVersion(raw: JsonElement?): String? {
            if (!readable(raw)) return null
            return when (raw) {
                is JsonPrimitive -> raw.contentOrNull?.let(::closedSyncTimestamp)
                is JsonObject -> listVersion(raw["database_value"]) ?: listVersion(raw["value"])
                else -> null
            }
        }

        private fun readable(raw: JsonElement?): Boolean = when (raw) {
            null -> false
            is JsonObject -> raw["read_access"] != JsonPrimitive(false) && (raw["value"]?.let(::readable) ?: true)
            else -> true
        }

        private fun databaseValue(raw: JsonElement?): String = if (raw is JsonObject) {
            raw.field("database_value").ifBlank { raw["value"]?.let(::databaseValue) ?: fieldValue(raw, false) }
        } else fieldValue(raw, false)

        fun exportFields(item: JsonObject): Map<String, String> = buildMap {
            for ((column, title) in columns) {
                val raw = item[column]
                if (!readable(raw)) continue
                put(title, if (column == "state") databaseValue(raw)
                    else fieldValue(raw, column == "assigned_user" || column == "new_closure_code"))
            }
            if ("terminal_model" in item) put("Модель терминала", item.field("terminal_model"))
        }

        private val columns = linkedMapOf(
            "number" to "Номер заявки", "short_description" to "Краткое описание", "state" to "Статус",
            "multicard_request_type" to "Тип заявки", "multicard_terminal_address" to "Адрес установки терминала",
            "multicard_name_client" to "Заказчик", "multicard_terminal_model" to "Модель POS-терминала",
            "description" to "Информация", "multicard_id_terminal" to "ID терминал", "multicard_comment_ing" to "Комментарий инженера",
            "multicard_additional_information" to "Доп. информация", "assigned_user" to "Исполнитель",
            "multicard_contact_person" to "Kонтактное лицо", "multicard_deadline" to "Предельный срок СУТС",
            "pb_sn_pos_install" to "SN POS установка", "pb_sn_pos_uninstall" to "SN POS демонтаж", "multicard_pos" to "Оборудование POS",
            "multicard_return_number_pos" to "Номер принятого оборудования POS", "multicard_pin_pad" to "Оборудование Pin Pad",
            "multicard_return_number_pin" to "Номер принятого оборудования PIN", "multicard_closing_date" to "Дата закрытия в МК",
            "resolved_at" to "Время \"Выполнена\"", "sys_created_at" to "Время регистрации", "new_closure_code" to "Код закрытия",
            "closure_notes" to "Решение",
        )
        private val textColumns = columns.filterKeys { it in setOf("description", "multicard_comment_ing", "multicard_additional_information", "closure_notes") }
    }
}
