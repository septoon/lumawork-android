package ru.lumastack.lumawork.data.gsm

import java.time.YearMonth
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class GsmWinterCoefficientTest {
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }
    private val period = YearMonth.of(2026, 12)

    @Test fun `reads month and authoritative effective rate`() = runBlocking {
        val response = api { request ->
            assertEquals("/api/v2/gsm/winter-coefficient", request.url.encodedPath)
            assertEquals("GET", request.method)
            assertEquals("Bearer token", request.header("Authorization"))
            assertEquals("2026-12", request.url.queryParameter("month"))
            200 to response()
        }.winterCoefficient("token", period)
        assertEquals(9.4, response.baseRate, 0.0)
        assertEquals(10.1, response.effectiveRate, 0.0)
        assertTrue(response.enabled)
        assertNull(response.manualOverride)
    }

    @Test fun `sends explicit true false and null and accepts server confirmation only`() = runBlocking {
        for (value in listOf(true, false, null)) {
            val response = api { request ->
                assertEquals("PUT", request.method)
                assertNull(request.url.query)
                val body = Buffer().also { request.body!!.writeTo(it) }
                val fields = json.parseToJsonElement(body.readUtf8()).jsonObject
                assertEquals(setOf("month", "override"), fields.keys)
                assertEquals(JsonPrimitive("2026-12"), fields["month"])
                assertEquals(value?.let(::JsonPrimitive) ?: JsonNull, fields["override"])
                200 to response(value)
            }.setWinterCoefficient("token", period, value)
            assertEquals(value, response.manualOverride)
            assertEquals(value != false, response.enabled)
        }
    }

    @Test fun `does not present an unconfirmed override as saved`() = runBlocking {
        assertTrue(runCatching {
            api { 200 to response() }.setWinterCoefficient("token", period, false)
        }.exceptionOrNull() is GsmProfileFailure.InvalidResponse)
    }

    @Test fun `rejects mismatched period and does not invent a fallback on 404`() = runBlocking {
        assertTrue(runCatching {
            api { 200 to response().replace("2026-12", "2026-11") }.winterCoefficient("token", period)
        }.exceptionOrNull() is GsmProfileFailure.InvalidResponse)
        assertEquals(404, (runCatching {
            api { 404 to "{}" }.winterCoefficient("token", period)
        }.exceptionOrNull() as? GsmProfileFailure.Http)?.code)
    }

    private fun response(value: Boolean? = null) =
        """{"month":"2026-12","percent":7,"months":[1,2,3,12],"override":$value,"enabled":${value != false},"baseRate":9.4,"effectiveRate":${if (value == false) 9.4 else 10.1}}"""

    private fun api(handler: (okhttp3.Request) -> Pair<Int, String>): OkHttpGsmProfileApi {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val (code, body) = handler(request)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(code).message("Test").body(body.toResponseBody()).build()
        }.build()
        return OkHttpGsmProfileApi("https://example.test", json, client)
    }
}
