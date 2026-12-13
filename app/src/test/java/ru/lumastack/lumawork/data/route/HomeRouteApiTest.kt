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
            assertEquals("POST", request.method)
            val payload = Json.parseToJsonElement(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
            assertEquals(Json.parseToJsonElement(
                """{"month":"2026-10","startOdometer":0,"endOdometer":120}""",
            ), payload)
        })
        assertEquals("report.xlsx отправлен на user@example.com.", api.sendGsmReport("token", "2026-10", 0, 120).message)
    }
    @Test fun `GSM report loads live daily totals with sources and passes the entered readings`() = runBlocking {
        val response = """{"month":"2028-02","startOdometer":123,"dailyMileage":[{"day":29,"odometer":150,"manualTotalKm":0,"totalKm":0,"components":[{"source":"manual","label":"Вручную","km":0}]},{"day":9,"odometer":139},{"day":8,"totalKm":17,"components":[{"source":"homeToWarehouse","label":"Дом → склад","km":17}]}]}"""
        val api = OkHttpRouteApi("https://api.test", client(response) { request ->
            assertEquals("GET", request.method)
            assertEquals("/api/v2/gsm/report/start-odometer", request.url.encodedPath)
            assertEquals("2028-02", request.url.queryParameter("month"))
            assertEquals("true", request.url.queryParameter("mileagePreview"))
            assertEquals("123", request.url.queryParameter("startOdometer"))
            assertEquals("150", request.url.queryParameter("endOdometer"))
        })
        assertEquals(
            GsmReportInputs(123, listOf(
                GsmReportDayMileage(8, totalKm = 17, components = listOf(GsmReportDayMileage.Component("Дом → склад", 17))),
                GsmReportDayMileage(9, odometer = 139),
                GsmReportDayMileage(29, odometer = 150, manualTotalKm = 0, totalKm = 0,
                    components = listOf(GsmReportDayMileage.Component("Вручную", 0))),
            )),
            api.reportInputs("token", "2028-02", GsmMileagePreview(123, 150)),
        )
    }
    @Test fun `saving a GSM day patches only changed fields and returns the server snapshot`() = runBlocking {
        val response = """{"month":"2028-02","dailyMileage":[{"day":7,"totalKm":3},{"day":29,"odometer":153,"manualTotalKm":0,"totalKm":0}]}"""
        val api = OkHttpRouteApi("https://api.test", client(response) { request ->
            assertEquals("PATCH", request.method)
            assertEquals("/api/v2/gsm/report/daily-mileage", request.url.encodedPath)
            assertEquals("true", request.url.queryParameter("mileagePreview"))
            val payload = Json.parseToJsonElement(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
            assertEquals(Json.parseToJsonElement(
                """{"month":"2028-02","day":29,"manualTotalKm":0}""",
            ), payload)
        })
        val original = GsmReportDayMileage(29, odometer = 150, totalKm = 25)
        assertEquals(
            listOf(GsmReportDayMileage(7, totalKm = 3), original.copy(odometer = 153, manualTotalKm = 0, totalKm = 0)),
            api.saveGsmMileageDay("token", "2028-02", GsmMileageDayChange(original, 150, 0)).dailyMileage,
        )
    }
    @Test fun `clearing both GSM day values sends explicit nulls and removes the date`() = runBlocking {
        val api = OkHttpRouteApi("https://api.test", client("""{"month":"2026-10","dailyMileage":[]}""") { request ->
            assertEquals("PATCH", request.method)
            val payload = Json.parseToJsonElement(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
            assertEquals(Json.parseToJsonElement(
                """{"month":"2026-10","day":9,"odometer":null,"manualTotalKm":null}""",
            ), payload)
        })
        assertTrue(api.saveGsmMileageDay(
            "token", "2026-10", GsmMileageDayChange(GsmReportDayMileage(9, 100, 0), null, null),
        ).dailyMileage.isEmpty())
    }
    @Test fun `GSM daily save requires a matching month and confirmation of changed values`() = runBlocking {
        val responses = listOf(
            """{"month":"2026-09","dailyMileage":[{"day":9,"manualTotalKm":0}]}""",
            """{"month":"2026-10","dailyMileage":[{"day":9,"manualTotalKm":7}]}""",
            """{"month":"2026-10"}""",
        )
        for (response in responses) {
            val api = OkHttpRouteApi("https://api.test", client(response))
            try {
                api.saveGsmMileageDay(
                    "token", "2026-10", GsmMileageDayChange(GsmReportDayMileage(9), null, 0),
                )
                fail("The server must confirm the save")
            } catch (failure: RouteFailure.Http) {
                assertEquals("Сервер не подтвердил сохранение пробега.", failure.message)
            }
        }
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
