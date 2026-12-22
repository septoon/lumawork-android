package ru.lumastack.lumawork.data.simpleone

import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import ru.lumastack.lumawork.domain.simpleone.*
import okhttp3.HttpUrl.Companion.toHttpUrl

class ClosedRequestsSyncTest {
    @Test fun `full list text needs no version or form and updates exported fields`() = runBlocking {
        val preview = "x".repeat(497) + "..."
        val full = "x".repeat(825) + " ИНН ТСП: 1234567890"
        val calls = mutableListOf<String>()
        val sync = SimpleOneClosedSyncClient("https://sd.test/v1", { url ->
            calls += url.toHttpUrl().encodedPath
            buildJsonObject { put("data", buildJsonObject { put("value", full) }) }
        }, { "wide" }, { "monthly" })
        val request = SimpleOneRequest("one", "REQ-one", description = preview, engineerComment = "ok",
            tableFields = mapOf("Информация" to preview, "Прочее" to "keep"))
        val result = sync.completeText(request)
        assertEquals(listOf("/v1/list-cell-value/itsm_request/description/one"), calls)
        assertEquals(full, result.description)
        assertEquals(full, result.tableFields["Информация"])
        assertEquals("keep", result.tableFields["Прочее"])
        assertEquals("ok", result.engineerComment)
        assertEquals("1234567890", closedMerchantTIN(result))
    }

    @Test fun `repeated preview uses one form for all long fields`() = runBlocking {
        val preview = "x".repeat(497) + "..."
        val full = "x".repeat(800)
        var forms = 0
        var cells = 0
        val sync = SimpleOneClosedSyncClient("https://sd.test/v1", { url ->
            val data = if ("/record/" in url) {
                forms++
                buildJsonObject {
                    put("description", full); put("multicard_comment_ing", "comment $full")
                    put("multicard_additional_information", "more $full"); put("closure_notes", "notes $full")
                }
            } else {
                cells++
                buildJsonObject { put("value", preview) }
            }
            buildJsonObject { put("data", data) }
        }, { "wide" }, { "monthly" })
        val result = sync.completeText(SimpleOneRequest("one", "REQ-one", description = preview,
            engineerComment = preview, additionalInformation = preview, resolution = preview))
        assertEquals(1, cells)
        assertEquals(1, forms)
        assertEquals(full, result.description)
        assertEquals("comment $full", result.engineerComment)
        assertEquals("more $full", result.additionalInformation)
        assertEquals("notes $full", result.resolution)
    }

    @Test fun `partial or unauthorized text cannot be accepted as full`() = runBlocking {
        val preview = "я".repeat(497) + "..."
        for (unauthorized in listOf(false, true)) {
            var forms = 0
            val sync = SimpleOneClosedSyncClient("https://sd.test/v1", { url ->
                if ("/record/" in url) forms++
                if (unauthorized) throw SimpleOneFailure.Unauthorized
                buildJsonObject { put("data", buildJsonObject { put("value", preview); put("description", preview) }) }
            }, { "wide" }, { "monthly" })
            val error = runCatching { sync.completeText(SimpleOneRequest("one", "REQ-one", description = preview)) }.exceptionOrNull()
            if (unauthorized) {
                assertTrue(error is SimpleOneFailure.Unauthorized)
                assertEquals(0, forms)
            } else assertEquals(422, (error as SimpleOneFailure.Http).status)
        }
    }

    @Test fun `unreadable malformed and display only versions use the authoritative cell`() = runBlocking {
        val version = "2026-11-09 12:00:00"
        for (raw in listOf(
            """{"read_access":false,"value":"$version"}""",
            """{"display_value":"$version"}""",
            """"09.11.2026 15:00:00"""",
            """"2026-02-30 12:00:00"""",
        )) {
            var cellCalls = 0
            val row = JsonObject(Json.parseToJsonElement(syncItem("one")).jsonObject +
                ("sys_updated_at" to Json.parseToJsonElement(raw)))
            val sync = SimpleOneClosedSyncClient("https://sd.test/v1", { url ->
                if (url.toHttpUrl().encodedPath.endsWith("/list/itsm_request")) buildJsonObject {
                    put("data", buildJsonObject { put("list", buildJsonArray { add(row) }) })
                } else { cellCalls++; Json.parseToJsonElement("""{"data":{"value":"$version"}}""").jsonObject }
            }, { "wide" }, { "monthly" })
            val result = sync.changes("user", ClosedRequestsSyncScope.All,
                ClosedRequestsSyncCursor(version, "one"), mapOf("one" to version)) {}
            assertTrue(result.changes.isEmpty())
            assertEquals(raw, 1, cellCalls)
        }
    }

    @Test fun `unchanged refresh uses one bounded list request and no per row version requests`() = runBlocking {
        val urls = mutableListOf<okhttp3.HttpUrl>()
        val version = "2026-11-09 12:00:00"
        val row = JsonObject(Json.parseToJsonElement(syncItem("z")).jsonObject +
            ("sys_updated_at" to JsonPrimitive(version)))
        val sync = SimpleOneClosedSyncClient("https://sd.test/v1", { url ->
            urls += url.toHttpUrl()
            if (url.toHttpUrl().encodedPath.endsWith("/list/itsm_request")) buildJsonObject {
                put("data", buildJsonObject { put("list", buildJsonArray { add(row) }) })
            } else Json.parseToJsonElement("""{"data":{"value":"$version"}}""").jsonObject
        }, { "wide" }, { "monthly" })
        val result = sync.changes("user", ClosedRequestsSyncScope.All,
            ClosedRequestsSyncCursor(version, "z"), mapOf("z" to version)) {}
        assertTrue(result.changes.isEmpty())
        assertEquals(1, urls.size)
        assertEquals("(wide)^sys_updated_at>=2026-11-09 12:00:00^ORDERBYDESCsys_updated_at^ORDERBYDESCsys_id",
            urls.single().queryParameter("condition"))
        assertTrue(urls.single().queryParameter("columns").orEmpty().split(',').contains("sys_updated_at"))
    }

    @Test fun `same second unknown row below saved sys id is imported using list versions`() = runBlocking {
        var cellCalls = 0
        val version = "2026-11-09 12:00:00"
        val rows = listOf("z", "a").map { id -> JsonObject(Json.parseToJsonElement(syncItem(id)).jsonObject +
            ("sys_updated_at" to buildJsonObject { put("database_value", version); put("display_value", "09.11.2026 15:00:00") })) }
        val sync = SimpleOneClosedSyncClient("https://sd.test/v1", { url ->
            if (url.toHttpUrl().encodedPath.endsWith("/list/itsm_request")) buildJsonObject {
                put("data", buildJsonObject { put("list", JsonArray(rows)) })
            } else { cellCalls++; Json.parseToJsonElement("""{"data":{"value":"$version"}}""").jsonObject }
        }, { "wide" }, { "monthly" })
        val result = sync.changes("user", ClosedRequestsSyncScope.All,
            ClosedRequestsSyncCursor(version, "z"), mapOf("z" to version)) {}
        assertEquals(listOf("REQ-a"), result.changes.mapNotNull { it.request?.number })
        assertEquals(0, cellCalls)
    }

    @Test fun `unreadable closure or classification fields cannot become a trusted ranking row`() {
        val readable = Json.parseToJsonElement("""{"sys_id":"id","number":"REQ1","multicard_request_type":"install","resolved_at":"2026-11-01 10:00:00","new_closure_code":"","description":"","multicard_additional_information":""}""").jsonObject
        // An explicitly readable empty closure is a real zero, not missing source data.
        assertEquals(0, ru.lumastack.lumawork.domain.analytics.workContribution(parseSimpleOneRequest(readable, SimpleOneRequestSource.Closed)).metrics.completedWithVisitCount)
        for (column in listOf("new_closure_code", "description", "multicard_additional_information")) {
            val denied = JsonObject(readable.toMutableMap().apply { put(column, buildJsonObject { put("read_access", false); put("value", "") }) })
            org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
                ru.lumastack.lumawork.domain.analytics.workContribution(parseSimpleOneRequest(denied, SimpleOneRequestSource.Closed))
            }
            val missing = JsonObject(readable.toMutableMap().apply { remove(column) })
            org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
                ru.lumastack.lumawork.domain.analytics.workContribution(parseSimpleOneRequest(missing, SimpleOneRequestSource.Closed))
            }
        }
    }

    @Test fun `ranking delta preserves explicit completion priority`() = runTest {
        val item = Json.parseToJsonElement(syncItem("one")).jsonObject.toMutableMap().apply {
            put("completed_at", JsonPrimitive("2026-10-30 10:00:00"))
            put("resolved_at", JsonPrimitive("2026-11-01 10:00:00"))
        }
        val sync = SimpleOneClosedSyncClient("https://sd.test/v1", { url ->
            if (url.toHttpUrl().encodedPath.endsWith("/list/itsm_request")) buildJsonObject {
                val requested = url.toHttpUrl().queryParameter("columns")?.split(',')?.toSet() ?: item.keys
                put("data", buildJsonObject { put("list", buildJsonArray { add(JsonObject(item.filterKeys { it in requested })) }) })
            } else Json.parseToJsonElement("""{"data":{"value":"2026-11-01 10:00:00"}}""").jsonObject
        }, { "wide" }, { "monthly" })
        val record = sync.changes("user", ClosedRequestsSyncScope.All, null, emptyMap()) {}.changes.single().request!!
        assertEquals("2026-10", ru.lumastack.lumawork.domain.analytics.workContribution(record).monthKey)
    }
    @Test fun `ranking delta preserves UTC across XLSX adaptation at month boundary`() = runTest {
        val item = Json.parseToJsonElement(syncItem("one")).jsonObject.toMutableMap().apply {
            put("resolved_at", JsonPrimitive("2026-10-31 22:00:00"))
        }
        val sync = SimpleOneClosedSyncClient("https://sd.test/v1", { url ->
            if (url.toHttpUrl().encodedPath.endsWith("/list/itsm_request")) buildJsonObject {
                put("data", buildJsonObject { put("list", buildJsonArray { add(JsonObject(item)) }) })
            } else Json.parseToJsonElement("""{"data":{"value":"2026-11-01 10:00:00"}}""").jsonObject
        }, { "wide" }, { "monthly" })
        val record = sync.changes("user", ClosedRequestsSyncScope.All, null, emptyMap()) {}.changes.single().request!!
        assertEquals("2026-11", ru.lumastack.lumawork.domain.analytics.workContribution(record).monthKey)
    }

    @Test fun `closed row completion overlaps at most four requests and commits in cursor order`() = runTest {
        var running = 0
        var maximum = 0
        val ids = listOf("h", "g", "f", "e", "d", "c", "b", "a")
        val sync = SimpleOneClosedSyncClient("https://sd.test/v1", { url ->
            val path = url.toHttpUrl().encodedPath
            if (path.endsWith("/list/itsm_request")) {
                Json.parseToJsonElement("""{"data":{"list":[${ids.joinToString(",") { syncItem(it) }}]}}""").jsonObject
            } else {
                running++
                maximum = maxOf(maximum, running)
                delay(100)
                running--
                Json.parseToJsonElement("""{"data":{"value":"2026-10-28 12:00:00"}}""").jsonObject
            }
        }, { "wide" }, { "monthly" })
        val result = sync.changes("user", ClosedRequestsSyncScope.All, null, emptyMap()) {}
        assertEquals(ids, result.changes.map { it.sysId })
        assertEquals(4, maximum)
        assertTrue(testScheduler.currentTime < 500)
    }

    @Test fun `older speculative cursor failure is ignored after ordered boundary is reached`() = runTest {
        val sync = SimpleOneClosedSyncClient("https://sd.test/v1", { url ->
            val path = url.toHttpUrl().encodedPath
            when {
                path.endsWith("/list/itsm_request") -> Json.parseToJsonElement(
                    """{"data":{"list":[${syncItem("z")},${syncItem("y")},${syncItem("x")}]}}""").jsonObject
                path.endsWith("/sys_updated_at/x") -> throw SimpleOneFailure.InvalidResponse
                path.endsWith("/sys_updated_at/y") -> {
                    delay(100)
                    Json.parseToJsonElement("""{"data":{"value":"2026-10-27 12:00:00"}}""").jsonObject
                }
                else -> Json.parseToJsonElement("""{"data":{"value":"2026-10-28 12:00:00"}}""").jsonObject
            }
        }, { "wide" }, { "monthly" })
        val boundary = ClosedRequestsSyncCursor("2026-10-28 12:00:00", "z")
        val result = sync.changes("user", ClosedRequestsSyncScope.All, boundary,
            mapOf("z" to "2026-10-28 12:00:00")) {}
        assertTrue(result.changes.isEmpty())
        assertEquals(boundary, result.cursor)
    }

    @Test fun `serial missing from list and record is fetched from its cell`() = runBlocking {
        for (serial in listOf("00001234", "")) {
            val paths = mutableListOf<String>()
            val incomplete = Json.parseToJsonElement(syncItem("one")).jsonObject.toMutableMap()
                .apply { remove("pb_sn_pos_install") }
            val sync = SimpleOneClosedSyncClient("https://sd.test/v1", { url ->
                val path = url.toHttpUrl().encodedPath
                paths += path
                when {
                    path.endsWith("/list/itsm_request") -> buildJsonObject {
                        put("data", buildJsonObject { put("list", buildJsonArray { add(JsonObject(incomplete)) }) })
                    }
                    path.contains("/record/") -> buildJsonObject { put("data", JsonObject(incomplete)) }
                    path.endsWith("/pb_sn_pos_install/one") -> buildJsonObject {
                        put("data", buildJsonObject { put("read_access", true); put("value", serial) })
                    }
                    path.endsWith("/sys_updated_at/one") -> Json.parseToJsonElement("""{"data":{"value":"2026-10-28 12:00:00"}}""").jsonObject
                    else -> error("Unexpected request: $path")
                }
            }, { "wide" }, { "monthly" })
            val result = sync.changes("user", ClosedRequestsSyncScope.All, null, emptyMap()) {}
            assertEquals(serial, result.changes.single().request!!.tableFields["SN POS установка"])
            assertEquals(1, paths.count { it.endsWith("/pb_sn_pos_install/one") })
            assertEquals(ClosedRequestsSyncCursor("2026-10-28 12:00:00", "one"), result.cursor)
        }
    }

    @Test fun `unreadable serial cell cannot silently erase an archived value`() = runBlocking {
        var cellCalls = 0
        val incomplete = Json.parseToJsonElement(syncItem("one")).jsonObject.toMutableMap()
            .apply { remove("pb_sn_pos_install") }
        val sync = SimpleOneClosedSyncClient("https://sd.test/v1", { url ->
            val path = url.toHttpUrl().encodedPath
            when {
                path.endsWith("/list/itsm_request") -> buildJsonObject {
                    put("data", buildJsonObject { put("list", buildJsonArray { add(JsonObject(incomplete)) }) })
                }
                path.contains("/record/") -> buildJsonObject { put("data", JsonObject(incomplete)) }
                path.endsWith("/pb_sn_pos_install/one") -> {
                    cellCalls++
                    Json.parseToJsonElement("""{"data":{"read_access":false,"value":""}}""").jsonObject
                }
                path.endsWith("/sys_updated_at/one") -> Json.parseToJsonElement("""{"data":{"value":"2026-10-28 12:00:00"}}""").jsonObject
                else -> error("Unexpected request: $path")
            }
        }, { "wide" }, { "monthly" })
        val error = runCatching { sync.changes("user", ClosedRequestsSyncScope.All, null, emptyMap()) {} }.exceptionOrNull()
        assertTrue(error is SimpleOneFailure)
        assertEquals(1, cellCalls)
    }

    @Test fun `list fallback retains equipment serial columns in the canonical export row`() {
        val raw = Json.parseToJsonElement(syncItem("one")).jsonObject.toMutableMap()
            .apply { put("pb_sn_pos_install", JsonPrimitive("00001234")) }
        val record = parseSimpleOneRequest(JsonObject(raw), SimpleOneRequestSource.Closed)
        assertEquals("00001234", record.tableFields["SN POS установка"])
    }

    @Test fun `invalid nonempty merchant TIN is repaired from the detail card`() = runBlocking {
        var details = 0
        val bad = Json.parseToJsonElement(syncItem("one")).jsonObject.toMutableMap()
            .apply { put("multicard_merchant_tin", JsonPrimitive("123...")) }
        val sync = SimpleOneClosedSyncClient("https://sd.test/v1", { url ->
            val path = url.toHttpUrl().encodedPath
            when {
                path.endsWith("/list/itsm_request") -> buildJsonObject { put("data", buildJsonObject { put("list", buildJsonArray { add(JsonObject(bad)) }) }) }
                path.contains("/record/") -> { details++; buildJsonObject { put("data", Json.parseToJsonElement(syncItem("one"))) } }
                else -> Json.parseToJsonElement("""{"data":{"value":"2026-10-28 12:00:00"}}""").jsonObject
            }
        }, { "wide" }, { "monthly" })
        val request = sync.changes("user", ClosedRequestsSyncScope.All, null, emptyMap()) {}.changes.single().request!!
        assertEquals("1234567890", request.tableFields["ИНН ТСП"])
        assertEquals(1, details)
    }

    @Test fun `a changed head is rescanned before committing its new boundary`() = runBlocking {
        var pages = 0
        val sync = SimpleOneClosedSyncClient("https://sd.test/v1", { url ->
            val path = url.toHttpUrl().encodedPath
            val body = when {
                path.endsWith("/list/itsm_request") -> {
                    pages++
                    val rows = if (pages == 1) syncItem("a") else "${syncItem("b")},${syncItem("a")}"
                    """{"data":{"list":[$rows]}}"""
                }
                path.endsWith("/sys_updated_at/b") -> """{"data":{"value":"2026-10-28 12:01:00"}}"""
                else -> """{"data":{"value":"2026-10-28 12:00:00"}}"""
            }
            Json.parseToJsonElement(body).jsonObject
        }, { "wide" }, { "monthly" })
        val result = sync.changes("user", ClosedRequestsSyncScope.All, null, emptyMap()) {}
        assertEquals(listOf("REQ-b", "REQ-a"), result.changes.map { it.number })
        assertEquals(ClosedRequestsSyncCursor("2026-10-28 12:01:00", "b"), result.cursor)
        assertEquals(4, pages)
    }

    @Test fun `excluded rows retain their server version without entering the closed archive`() = runBlocking {
        val excluded = Json.parseToJsonElement(syncItem("cancelled")).jsonObject.toMutableMap()
            .apply { put("state", JsonPrimitive("cancelled")) }
        val sync = SimpleOneClosedSyncClient("https://sd.test/v1", { url ->
            if (url.toHttpUrl().encodedPath.endsWith("/list/itsm_request"))
                buildJsonObject { put("data", buildJsonObject { put("list", buildJsonArray { add(JsonObject(excluded)) }) }) }
            else Json.parseToJsonElement("""{"data":{"value":"2026-10-28 12:00:00"}}""").jsonObject
        }, { "wide" }, { "monthly" })
        val change = sync.changes("user", ClosedRequestsSyncScope.All, null, emptyMap()) {}.changes.single()
        assertNull(change.request)
        assertEquals("REQ-cancelled", change.number)
        assertEquals("2026-10-28 12:00:00", change.cursor.updatedAt)
    }

    @Test fun `monthly sync uses the same employee and month options as iOS without filtering the whole archive`() = runBlocking {
        var condition = ""
        val query = ClosedRequestsArchiveQuery("111", "222", "333", "444", "555")
        val sync = SimpleOneClosedSyncClient("https://sd.test/v1", { url ->
            condition = url.toHttpUrl().queryParameter("condition").orEmpty()
            Json.parseToJsonElement("""{"status":"OK","data":{"list":[]}}""").jsonObject
        }, { "wide" }, query::monthlyCondition)
        assertTrue(sync.changes("999", ClosedRequestsSyncScope.Monthly, null, emptyMap()) {}.changes.isEmpty())
        assertEquals("((multicard_engineer=999^ORassigned_user=999^ORengineer_schedule.employee=999)^(resolved_atONopt:444^ORresolved_atONopt:555))^ORDERBYDESCsys_updated_at^ORDERBYDESCsys_id", condition)
    }

    @Test fun `known versions stop at the boundary without fetching unchanged cards or older pages`() = runBlocking {
        val paths = mutableListOf<String>()
        val sync = SimpleOneClosedSyncClient("https://sd.test/v1", { url ->
            val path = url.toHttpUrl().encodedPath
            paths += path
            val body = when {
                path.endsWith("/list/itsm_request") -> """{"data":{"list":[${syncItem("z")},${syncItem("y")},${syncItem("x")}]}}"""
                path.endsWith("/sys_updated_at/x") -> """{"data":{"value":"2026-10-27 12:00:00"}}"""
                else -> """{"data":{"value":"2026-10-28 12:00:00"}}"""
            }
            Json.parseToJsonElement(body).jsonObject
        }, { "wide" }, { "monthly" })
        val batch = sync.changes("user", ClosedRequestsSyncScope.All, ClosedRequestsSyncCursor("2026-10-28 12:00:00", "z"),
            mapOf("z" to "2026-10-28 12:00:00", "y" to "2026-10-28 12:00:00")) {}
        assertTrue(batch.changes.isEmpty())
        assertEquals(4, paths.size)
        assertEquals(1, paths.count { it.endsWith("/list/itsm_request") })
    }

    @Test fun `missing export field is completed from record independently of user column preset`() = runBlocking {
        var detailCalls = 0
        val missing = Json.parseToJsonElement(syncItem("one")).jsonObject.toMutableMap().apply { remove("multicard_terminal_model") }
        val full = Json.parseToJsonElement(syncItem("one")).jsonObject.toMutableMap().apply { put("multicard_terminal_model", JsonPrimitive("PAX D270")) }
        val sync = SimpleOneClosedSyncClient("https://sd.test/v1", { url ->
            val path = url.toHttpUrl().encodedPath
            when {
                path.endsWith("/list/itsm_request") -> buildJsonObject { put("data", buildJsonObject { put("list", buildJsonArray { add(JsonObject(missing)) }) }) }
                path.contains("/record/") -> { detailCalls++; buildJsonObject { put("data", JsonObject(full)) } }
                else -> Json.parseToJsonElement("""{"data":{"value":"2026-10-28 12:00:00"}}""").jsonObject
            }
        }, { "wide" }, { "monthly" })
        val record = sync.changes("user", ClosedRequestsSyncScope.All, null, emptyMap()) {}.changes.single().request!!
        assertEquals("PAX D270", record.terminalModel)
        assertEquals("PAX D270", record.tableFields["Модель POS-терминала"])
        assertEquals(1, detailCalls)
    }

    @Test fun `sync obtains versions from list cell when user columns omit updated at`() = runBlocking {
        val paths = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val path = chain.request().url.encodedPath
            paths += path
            val body = when {
                path == "/v1/list/itsm_request" -> """{"status":"OK","data":{"list":[${syncItem("new")},${syncItem("old")}]}}"""
                path.endsWith("/sys_updated_at/new") -> """{"status":"OK","data":{"read_access":true,"value":"2026-10-28 12:00:00"}}"""
                path.endsWith("/sys_updated_at/old") -> """{"status":"OK","data":{"value":"2026-10-26 12:00:00"}}"""
                else -> error("Unexpected request: $path")
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        val records = OkHttpSimpleOneApi("https://sd.test/v1", client, closedArchiveCondition = { "wide" })
            .closedRequestsSince("user", "auth", "2026-10-27 12:00:00")
        assertEquals(listOf("REQ-new"), records.map { it.number })
        assertEquals("2026-10-28 12:00:00", records.single().sysUpdatedAt)
        assertTrue(paths.contains("/v1/list-cell-value/itsm_request/sys_updated_at/new"))
        assertFalse(paths.any { "/record/" in it })
    }

    @Test fun `unreadable version fails without returning an incomplete sync`() = runBlocking {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val body = if (chain.request().url.encodedPath == "/v1/list/itsm_request")
                """{"status":"OK","data":{"list":[${syncItem("one")}]}}"""
            else """{"status":"OK","data":{"read_access":false,"value":"2026-10-28 12:00:00"}}"""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        val result = runCatching { OkHttpSimpleOneApi("https://sd.test/v1", client, closedArchiveCondition = { "wide" })
            .closedRequestsSince("user", "auth", "2026-10-27 12:00:00") }
        assertTrue(result.exceptionOrNull() is SimpleOneFailure.InvalidResponse)
    }
}

internal fun syncItem(id: String, version: String? = null): String = buildJsonObject {
    listOf("number", "short_description", "state", "multicard_request_type", "multicard_terminal_address",
        "multicard_name_client", "multicard_terminal_model", "description", "multicard_id_terminal", "multicard_comment_ing",
        "multicard_additional_information", "assigned_user", "multicard_contact_person", "multicard_deadline",
        "pb_sn_pos_install", "pb_sn_pos_uninstall", "multicard_pos", "multicard_return_number_pos", "multicard_pin_pad",
        "multicard_return_number_pin", "multicard_closing_date", "resolved_at", "sys_created_at", "new_closure_code", "closure_notes")
        .forEach { put(it, "") }
    put("sys_id", id); put("number", "REQ-$id"); put("state", "closed"); put("multicard_request_type", "install")
    put("resolved_at", "2026-10-28 10:00:00"); put("sys_created_at", "2026-10-27 10:00:00")
    put("new_closure_code", "Решено с выездом"); put("multicard_merchant_tin", "1234567890")
    version?.let { put("sys_updated_at", it) }
}.toString()
