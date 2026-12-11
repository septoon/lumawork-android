package ru.lumastack.lumawork.data.route

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import ru.lumastack.lumawork.domain.route.*
import ru.lumastack.lumawork.data.fuel.OkHttpFuelApi
import ru.lumastack.lumawork.domain.fuel.FuelDraft

class HomeRouteApiTest {
    @Test fun `previous route history keeps endpoints and both work types across months`() = runBlocking {
        val response = """{"records":[{"date":"2026-09-30","workType":"ARM","distanceKm":12,"stops":[{"address":"Склад"},{"address":"Клиент"},{"address":"Дом"}]}]}"""
        val api = OkHttpRouteApi("https://api.test", client(response) { request ->
            assertEquals("GET", request.method)
            assertEquals("/api/v2/routes", request.url.encodedPath)
            assertEquals("2026-10-01", request.url.queryParameter("to"))
            assertNull(request.url.queryParameter("from"))
        })
        val settings = RouteSettings("Склад", "Дом")
        val history = api.fetchHistory("token", "2026-10-01", settings)
        assertEquals(1, history.size)
        assertEquals(RouteWorkType.Arm, history.single().workType)
        assertEquals("Дом", history.single().stops.last().address)
        assertEquals(RouteEndpointKind.Home, previousRouteFinishKind(history, "2026-10-01", RouteWorkType.Pos, settings))
    }
    private fun client(response: String, inspect: (Request) -> Unit = {}) = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        assertEquals("Bearer token", request.header("Authorization"))
        inspect(request)
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(response.toResponseBody()).build()
    }.build()
    @Test fun `delivery preferences load and save custom recipient without changing account`() = runBlocking {
        val response = """{"settings":{"autoEnabled":false,"time":"08:35","timeZone":"Europe/Simferopol","recipientEmail":"other@example.com","effectiveEmail":"other@example.com"}}"""
        val api = OkHttpRouteApi("https://api.test", client(response) { request ->
            assertEquals("/api/v2/gsm/delivery-settings", request.url.encodedPath)
            if (request.method == "PUT") {
                val payload = Json.parseToJsonElement(Buffer().also { request.body!!.writeTo(it) }.readUtf8()).jsonObject
                assertEquals("08:35", payload["time"]!!.jsonPrimitive.content)
                assertEquals("false", payload["autoEnabled"]!!.jsonPrimitive.content)
                assertEquals("other@example.com", payload["recipientEmail"]!!.jsonPrimitive.content)
            }
        })
        val loaded = api.deliverySettings("token")
        assertFalse(loaded.autoEnabled)
        assertEquals(loaded, api.saveDeliverySettings("token", loaded))
    }
    @Test fun `clearing recipient sends explicit null to restore account email`() = runBlocking {
        val response = """{"settings":{"autoEnabled":true,"time":"22:00","timeZone":"Europe/Simferopol","recipientEmail":null,"effectiveEmail":"user@example.com"}}"""
        val api = OkHttpRouteApi("https://api.test", client(response) { request ->
            val payload = Json.parseToJsonElement(Buffer().also { request.body!!.writeTo(it) }.readUtf8()).jsonObject
            assertEquals(kotlinx.serialization.json.JsonNull, payload["recipientEmail"])
        })
        val saved = api.saveDeliverySettings("token", GsmDeliverySettings())
        assertNull(saved.recipientEmail)
        assertEquals("22:00", saved.time)
        assertEquals("user@example.com", saved.effectiveEmail)
    }
    @Test fun `archive day delete sends authenticated date scoped DELETE`() = runBlocking {
        val api = OkHttpRouteApi("https://api.test", client("") { request ->
            assertEquals("DELETE", request.method)
            assertEquals("/api/v2/routes/2026-10-23", request.url.encodedPath)
            assertNull(request.url.queryParameter("workType"))
        })
        api.deleteDay("token", "2026-10-23")
    }

    @Test fun `scoped delete uses a separate endpoint so older servers cannot delete the whole day`() = runBlocking {
        val api = OkHttpRouteApi("https://api.test", client("") { request ->
            assertEquals("DELETE", request.method)
            assertEquals("/api/v2/routes/2026-10-23/work-types/ARM", request.url.encodedPath)
        })
        api.deleteRoute("token", "2026-10-23", RouteWorkType.Arm)
    }

    @Test fun `ARM query and report payload match iOS work type contract`() = runBlocking {
        val settings = RouteSettings("Новый склад", "Новый дом")
        val api = OkHttpRouteApi("https://api.test", client("""{"records":[{"date":"2026-10-16","workType":"ARM","distanceKm":22,"startEndpointKind":"home","finishEndpointKind":"warehouse","stops":[{"address":"Старый дом"},{"address":"Старый склад"}]}]}""") { request ->
            if (request.method == "GET") assertEquals("ARM", request.url.queryParameter("workType"))
            else {
                val payload = Json.parseToJsonElement(Buffer().also { request.body!!.writeTo(it) }.readUtf8()).jsonObject
                assertEquals("ARM", payload["workType"]!!.jsonPrimitive.content)
                assertEquals("true", payload["sent"]!!.jsonPrimitive.content)
                assertEquals("home", payload["startEndpointKind"]!!.jsonPrimitive.content)
                assertEquals("warehouse", payload["finishEndpointKind"]!!.jsonPrimitive.content)
            }
        })
        val day = api.fetchDay("token", "2026-10-16", settings, RouteWorkType.Arm)!!
        assertEquals(22, day.distanceKm)
        assertEquals(RouteEndpointKind.Home, day.startEndpointKind)
        assertEquals(RouteEndpointKind.Warehouse, day.finishEndpointKind)
        api.sendDay("token", day)
    }
    @Test fun `generated report without email confirmation must not count as sent`() = runBlocking {
        val api = OkHttpRouteApi("https://api.test", client("""{"success":true,"generated":true,"sent":false}"""))
        try { api.sendGsmReport("token", "2026-10"); fail("Email delivery must be confirmed") }
        catch (failure: RouteFailure.Http) { assertTrue(failure.message!!.contains("письмо не отправлено")) }
    }
    @Test fun `GSM report sends the selected month and both odometers`() = runBlocking {
        val api = OkHttpRouteApi("https://api.test", client("""{"success":true,"status":"SENT","outputFileName":"report.xlsx","sentToEmail":"user@example.com"}""") { request ->
            assertEquals("/api/v2/gsm/report", request.url.encodedPath)
            val payload = Json.parseToJsonElement(Buffer().also { request.body!!.writeTo(it) }.readUtf8()).jsonObject
            assertEquals("2026-10", payload["month"]!!.jsonPrimitive.content)
            assertEquals(JsonPrimitive(0), payload["startOdometer"])
            assertEquals(JsonPrimitive(120), payload["endOdometer"])
        })
        assertEquals("report.xlsx отправлен на user@example.com.", api.sendGsmReport("token", "2026-10", 0, 120).message)
    }
    @Test fun `GSM report sends dated readings and preserves a manual zero estimate`() = runBlocking {
        val api = OkHttpRouteApi("https://api.test", client("""{"success":true,"status":"SENT"}""") { request ->
            assertEquals("/api/v2/gsm/report/daily-mileage", request.url.encodedPath)
            val payload = Json.parseToJsonElement(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
            assertEquals(Json.parseToJsonElement(
                """{"month":"2028-02","startOdometer":100,"dailyMileage":[{"day":12,"odometer":125},{"day":29,"estimatedKm":0}]}""",
            ), payload)
        })
        api.sendGsmReport("token", "2028-02", startOdometer = 100, dailyMileage = listOf(
            GsmReportDayMileage(12, 125, null), GsmReportDayMileage(29, null, 0),
        ))
        Unit
    }
    @Test fun `GSM report sends the closing odometer and the last day estimate together`() = runBlocking {
        val api = OkHttpRouteApi("https://api.test", client("""{"success":true,"status":"SENT"}""") { request ->
            assertEquals("/api/v2/gsm/report/daily-mileage", request.url.encodedPath)
            val payload = Json.parseToJsonElement(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
            assertEquals(Json.parseToJsonElement(
                """{"month":"2028-02","startOdometer":100,"endOdometer":150,"dailyMileage":[{"day":29,"estimatedKm":7}]}""",
            ), payload)
        })
        api.sendGsmReport(
            "token", "2028-02", startOdometer = 100, endOdometer = 150,
            dailyMileage = listOf(GsmReportDayMileage(29, null, 7)),
        )
        Unit
    }
    @Test fun `GSM report loads the starting odometer and estimates for the selected month`() = runBlocking {
        val api = OkHttpRouteApi("https://api.test", client("""{"month":"2026-10","startOdometer":123456,"dailyMileage":[{"day":9,"estimatedKm":0},{"day":31,"estimatedKm":23}]}""") { request ->
            assertEquals("/api/v2/gsm/report/start-odometer", request.url.encodedPath)
            assertEquals("2026-10", request.url.queryParameter("month"))
        })
        assertEquals(GsmReportInputs(123456, mapOf(9 to 0, 31 to 23)), api.reportInputs("token", "2026-10"))
    }
    @Test fun `GSM report sends an explicit removal without any daily entries`() = runBlocking {
        val api = OkHttpRouteApi("https://api.test", client("""{"success":true,"status":"SENT"}""") { request ->
            assertEquals("/api/v2/gsm/report/daily-mileage", request.url.encodedPath)
            val payload = Json.parseToJsonElement(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
            assertEquals(Json.parseToJsonElement(
                """{"month":"2026-10","startOdometer":100,"removedEstimatedMileageDays":[9]}""",
            ), payload)
        })
        api.sendGsmReport("token", "2026-10", startOdometer = 100, removedEstimatedMileageDays = listOf(9))
        Unit
    }
    @Test fun `fuel type is sent and survives server round trip`() = runBlocking {
        val json = Json { ignoreUnknownKeys = true }
        val api = OkHttpFuelApi("https://api.test", json, client = client("""{"id":"fuel1","date":"2026-10-16","fuelType":"АИ-95","liters":10.5,"fuelCost":800}""") { request ->
            val payload = Json.parseToJsonElement(Buffer().also { request.body!!.writeTo(it) }.readUtf8()).jsonObject
            assertEquals("АИ-95", payload["fuelType"]!!.jsonPrimitive.content)
        })
        val saved = api.create("token", FuelDraft(date = "2026-10-16", fuelType = "АИ-95", liters = "10,5", fuelCost = "800"))
        assertEquals("АИ-95", FuelDraft(saved).fuelType)
        assertEquals(10.5, saved.liters!!, 0.0)
    }
}
