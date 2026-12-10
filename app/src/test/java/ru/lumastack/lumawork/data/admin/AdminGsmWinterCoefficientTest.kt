package ru.lumastack.lumawork.data.admin

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdminGsmWinterCoefficientTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun api(response: (Request) -> String) = OkHttpAdminApi("https://admin.test", json,
        OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("/api/v2/admin/gsm-winter-coefficient", request.url.encodedPath)
            assertEquals("Bearer test-token", request.header("Authorization"))
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(response(request).toResponseBody()).build()
        }.build())

    @Test fun getUsesServerPolicyAndSortsMonths() = runBlocking {
        val admin = api { request ->
            assertEquals("GET", request.method)
            """{"percent":7,"months":[12,1,2,3]}"""
        }
        assertEquals(AdminGsmWinterCoefficient(7.0, listOf(1, 2, 3, 12)), admin.gsmWinterCoefficient("test-token"))
    }

    @Test fun putSupportsAnEmptyMonthList() = runBlocking {
        val changed = AdminGsmWinterCoefficient(7.25, emptyList())
        val admin = api { request ->
            assertEquals("PUT", request.method)
            val sent = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            assertEquals(changed, json.decodeFromString<AdminGsmWinterCoefficient>(sent))
            """{"percent":7.25,"months":[]}"""
        }
        assertEquals(changed, admin.setGsmWinterCoefficient("test-token", changed))
    }

    @Test fun malformedResponsesAreNotTreatedAsSuccess() = runBlocking {
        for (body in listOf("{}","""{"percent":7,"months":[1,1]}""","""{"percent":7,"months":[13]}""")) {
            assertTrue(runCatching { api { body }.gsmWinterCoefficient("test-token") }.exceptionOrNull()
                is AdminFailure.InvalidResponse)
        }
    }

    @Test fun percentAcceptsDotOrCommaAndEnforcesBounds() {
        assertEquals(7.25, parseAdminWinterPercent("7,25")!!, 0.0)
        assertEquals(7.25, parseAdminWinterPercent("7.25")!!, 0.0)
        assertEquals(100.0, parseAdminWinterPercent("100")!!, 0.0)
        for (value in listOf("-1", "100.01", "7.123", "1e1", "", "NaN")) {
            assertNull(parseAdminWinterPercent(value))
        }
    }
}
