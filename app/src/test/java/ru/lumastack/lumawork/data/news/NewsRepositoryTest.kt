package ru.lumastack.lumawork.data.news

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import ru.lumastack.lumawork.domain.model.AppSession
import ru.lumastack.lumawork.domain.model.AppUser

class NewsRepositoryTest {
    @get:Rule val files = TemporaryFolder()

    @Test fun `search encodes Cyrillic and plus and retains the returned cursor`() = runBlocking {
        val api = repository { request ->
            assertEquals("Bearer fixture", request.header("Authorization"))
            assertEquals("Ремонт +", request.url.queryParameter("q"))
            assertEquals("more+page", request.url.queryParameter("cursor"))
            response(request, 200, """{"items":[],"nextCursor":null,"searchQuery":"Ремонт +"}""")
        }
        val page = api.page("Ремонт +", "more+page")
        assertTrue(page.items.isEmpty())
        assertNull(page.nextCursor)
    }

    @Test fun `unfiltered or unrecognized pages cannot replace search results`() = runBlocking {
        for (status in listOf(200, 400)) {
            val api = repository { request ->
                response(request, status, if (status == 400) """{"error":"VALIDATION_ERROR"}"""
                    else """{"items":[],"nextCursor":null}""")
            }
            assertTrue(runCatching { api.page("Склад", null) }.exceptionOrNull() is NewsFailure.SearchUnavailable)
        }
    }

    @Test fun `cover auth is never sent to another origin or an editor route`() = runBlocking {
        val api = repository { error("Unexpected request") }
        assertNull(api.cover(NewsCover("1", "https://attacker.test/api/v2/news/2/cover/1", 800, 600), false))
        assertNull(api.cover(NewsCover("1", "/api/v2/admin/news/2/cover/1", 800, 600), false))
    }

    private fun repository(handle: (Request) -> Response): NewsRepository {
        val session = AppSession("fixture", AppUser("reader", "reader@example.test", "user"))
        val client = OkHttpClient.Builder().addInterceptor { handle(it.request()) }.build()
        return NewsRepository(files.root, "https://api.test", session, client)
    }

    private fun response(request: Request, status: Int, body: String) = Response.Builder()
        .request(request).protocol(Protocol.HTTP_1_1).code(status).message("test").body(body.toResponseBody()).build()
}
