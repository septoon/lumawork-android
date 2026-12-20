package ru.lumastack.lumawork.data.news

import ru.lumastack.lumawork.appHttpBuilder

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import ru.lumastack.lumawork.domain.model.AppSession

@Serializable
data class NewsCover(val id: String, val url: String, val width: Int, val height: Int)

@Serializable
data class NewsSummary(val id: String, val title: String?, val cover: NewsCover?, val textPreview: String?, val publishedAt: String) {
    val headline: String get() = title ?: textPreview.orEmpty()
}

@Serializable
data class NewsArticle(val id: String, val title: String?, val cover: NewsCover?, val text: String, val publishedAt: String)

@Serializable
data class NewsPage(val items: List<NewsSummary>, val nextCursor: String?, val searchQuery: String? = null)

@Serializable
private data class ArticleResponse(val item: NewsArticle)

@Serializable
private data class ErrorResponse(val error: String? = null)

sealed class NewsFailure(message: String) : IOException(message) {
    class Http(val status: Int, val code: String?) : NewsFailure(when (status) {
        401 -> "Сессия истекла. Войдите в приложение снова."
        403 -> "Доступ к новостям закрыт."
        404 -> "Новость больше недоступна."
        else -> "Не удалось загрузить новости."
    })
    data object SearchUnavailable : NewsFailure("Сервер пока не поддерживает поиск по новостям.")
    data object QueryTooLong : NewsFailure("Сократите запрос до 160 символов.")
}

class NewsRepository internal constructor(
    storageRoot: File,
    origin: String,
    private val session: AppSession,
    private val client: OkHttpClient,
) {
    constructor(context: Context, origin: String, session: AppSession) : this(
        File(context.applicationContext.noBackupFilesDir, "news-reader"), origin, session,
        appHttpBuilder().followRedirects(false).followSslRedirects(false).build()
    )

    private val directory = File(storageRoot, digest(session.user.id))
    private val base = origin.toHttpUrl()
    private val json = Json { ignoreUnknownKeys = true }
    @Volatile private var revoked = false
    private val cacheLock = kotlinx.coroutines.sync.Mutex()
    private val feedUrl = base.newBuilder().encodedPath("/api/v2/news").build()

    suspend fun cachedFeed(): List<NewsSummary>? = read("feed.json", 1024 * 1024)?.let {
        runCatching { json.decodeFromString<List<NewsSummary>>(it.decodeToString()) }.getOrNull()
    }

    suspend fun saveFeed(items: List<NewsSummary>) {
        write("feed.json", json.encodeToString(items.take(200)).encodeToByteArray())
    }

    suspend fun page(query: String, cursor: String?): NewsPage {
        if (query.codePointCount(0, query.length) > 160) throw NewsFailure.QueryTooLong
        val url = feedUrl.newBuilder().addQueryParameter("limit", "30").apply {
            if (query.isNotEmpty()) addQueryParameter("q", query)
            if (cursor != null) addQueryParameter("cursor", cursor)
        }.build()
        val response = try {
            json.decodeFromString<NewsPage>(request(url, 1024 * 1024).decodeToString())
        } catch (error: NewsFailure.Http) {
            if (query.isNotEmpty() && error.status == 400 && error.code == "VALIDATION_ERROR") {
                throw NewsFailure.SearchUnavailable
            }
            if (error.status == 401 || error.status == 403) clear()
            throw error
        }
        if (query.isNotEmpty() && response.searchQuery != query) throw NewsFailure.SearchUnavailable
        return response
    }

    suspend fun cachedArticle(id: String): NewsArticle? =
        read("article-${digest(id)}.json", ARTICLE_MAX_BYTES)?.let {
            runCatching { json.decodeFromString<NewsArticle>(it.decodeToString()) }.getOrNull()?.takeIf { item -> item.id == id }
        }

    suspend fun article(id: String): NewsArticle {
        val name = "article-${digest(id)}.json"
        val url = feedUrl.newBuilder().addPathSegment(id).build()
        try {
            val bytes = request(url, ARTICLE_MAX_BYTES)
            val article = json.decodeFromString<ArticleResponse>(bytes.decodeToString()).item
            if (article.id != id) throw IOException("News response id mismatch")
            write(name, json.encodeToString(article).encodeToByteArray())
            trim("article-", 24)
            return article
        } catch (error: NewsFailure.Http) {
            if (error.status == 401 || error.status == 403) clear()
            if (error.status == 404) withContext(Dispatchers.IO) { File(directory, name).delete() }
            throw error
        }
    }

    suspend fun cover(cover: NewsCover, offline: Boolean): ByteArray? {
        if (cover.width !in 1..1800 || cover.height !in 1..1800) return null
        val url = base.resolve(cover.url) ?: return null
        if (url.scheme != base.scheme || url.host != base.host || url.port != base.port ||
            !url.encodedPath.startsWith("/api/v2/news/") || !url.encodedPath.endsWith("/cover/${cover.id}")) return null
        val name = "cover-${digest(cover.id)}.webp"
        read(name, COVER_MAX_BYTES)?.let { return it }
        if (offline) return null
        val data = request(url, COVER_MAX_BYTES)
        write(name, data)
        trim("cover-", 36)
        return data
    }

    private suspend fun request(url: okhttp3.HttpUrl, maxBytes: Long): ByteArray =
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(Request.Builder().url(url).header("Authorization", "Bearer ${session.token}").build())
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)

                override fun onResponse(call: Call, response: Response) {
                    try {
                        val bytes = response.use {
                            val source = it.body.source()
                            if (source.request(maxBytes + 1)) throw IOException("News response too large")
                            val data = source.readByteArray()
                            if (!it.isSuccessful) {
                                val code = runCatching { json.decodeFromString<ErrorResponse>(data.decodeToString()).error }.getOrNull()
                                throw NewsFailure.Http(it.code, code)
                            }
                            data
                        }
                        continuation.resume(bytes)
                    } catch (error: Exception) {
                        continuation.resumeWithException(error)
                    }
                }
            })
        }

    private suspend fun read(name: String, limit: Long): ByteArray? = withContext(Dispatchers.IO) {
        val file = File(directory, name)
        if (revoked || !file.isFile || file.length() > limit) null else runCatching { AtomicFile(file).readFully() }.getOrNull()
    }

    private suspend fun write(name: String, bytes: ByteArray) = withContext(Dispatchers.IO) {
        cacheLock.withLock {
            currentCoroutineContext().ensureActive()
            if (revoked) return@withLock
            directory.mkdirs()
            val file = AtomicFile(File(directory, name))
            val output = runCatching { file.startWrite() }.getOrNull() ?: return@withLock
            try {
                output.write(bytes)
                currentCoroutineContext().ensureActive()
                if (revoked) file.failWrite(output) else file.finishWrite(output)
            } catch (error: Exception) {
                file.failWrite(output)
                if (error !is IOException) throw error
            }
        }
    }

    private suspend fun trim(prefix: String, limit: Int) = withContext(Dispatchers.IO) {
        directory.listFiles { file -> file.name.startsWith(prefix) && !file.name.endsWith(".new") }
            ?.sortedByDescending(File::lastModified)?.drop(limit)?.forEach(File::delete)
    }

    private suspend fun clear() {
        revoked = true
        withContext(Dispatchers.IO) { cacheLock.withLock { directory.deleteRecursively() } }
    }

    private companion object {
        const val ARTICLE_MAX_BYTES = 256L * 1024
        const val COVER_MAX_BYTES = 4L * 1024 * 1024

        fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
            .digest(value.encodeToByteArray()).joinToString("") { "%02x".format(it) }
    }
}
