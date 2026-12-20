package ru.lumastack.lumawork.data.auth

import ru.lumastack.lumawork.appHttpBuilder

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import ru.lumastack.lumawork.domain.model.AppSession
import ru.lumastack.lumawork.domain.model.AppUser
import ru.lumastack.lumawork.domain.model.UserProfile
import java.util.Base64

interface AuthApi {
    suspend fun requestCode(email: String)
    suspend fun verifyCode(email: String, code: String): AppSession
    suspend fun currentUser(token: String): AppUser
    suspend fun syncRouteAddresses(token: String, simpleOneAuth: String?): AppUser = currentUser(token)
    suspend fun logout(token: String)
    suspend fun deleteAccount(token: String, confirmationEmail: String)
    suspend fun updateProfile(token: String, profile: UserProfile): AppUser
    suspend fun uploadAvatar(token: String, bytes: ByteArray): AppUser
    suspend fun deleteAvatar(token: String): AppUser
}

sealed class AuthFailure(message: String, cause: Throwable? = null) : Exception(message, cause) {
    data object AccessRevoked : AuthFailure(
        "Доступ был отозван. Для восстановления обратитесь в поддержку contact@lumastack.ru.",
    )

    class Http(val status: Int, message: String) : AuthFailure(message)
    class Network(cause: IOException) : AuthFailure("Не удалось войти. Проверьте подключение к интернету.", cause)
    data object InvalidResponse : AuthFailure("Не удалось войти. Попробуйте ещё раз.")
}

class OkHttpAuthApi(
    baseOrigin: String,
    private val client: OkHttpClient = defaultClient(),
    private val json: Json = defaultJson,
    private val deviceHeaders: Map<String, String> = emptyMap(),
) : AuthApi {
    private val origin = baseOrigin.trimEnd('/')

    override suspend fun requestCode(email: String) {
        val request = post("/auth/request-code", RequestCodeBody(email))
        execute(request) { requireSuccess(it) }
    }

    override suspend fun verifyCode(email: String, code: String): AppSession {
        val request = post("/auth/verify-code", VerifyCodeBody(email, code))
        return execute(request) { response ->
            val body = requireSuccess(response)
            decode(body)
        }
    }

    override suspend fun currentUser(token: String): AppUser = withContext(Dispatchers.IO) {
        val request = requestBuilder("/me", token).get().build()
        execute(request, timeoutSeconds = 8) { response ->
            val body = requireSuccess(response)
            decode<CurrentUserResponse>(body).user
        }
    }

    override suspend fun logout(token: String) {
        val request = requestBuilder("/auth/logout", token)
            .post(ByteArray(0).toRequestBody(null))
            .build()
        execute(request) { requireSuccess(it) }
    }

    override suspend fun deleteAccount(token: String, confirmationEmail: String) {
        val request = requestBuilder("/api/v2/account/delete", token)
            .post(json.encodeToString(AccountDeletionBody(confirmationEmail)).toRequestBody(JSON_MEDIA_TYPE))
            .build()
        execute(request) { response ->
            if (response.code != 204) {
                requireSuccess(response, "Не удалось удалить аккаунт. Попробуйте ещё раз.")
                throw AuthFailure.InvalidResponse
            }
        }
    }

    override suspend fun syncRouteAddresses(token: String, simpleOneAuth: String?): AppUser = withContext(Dispatchers.IO) {
        val request = requestBuilder("/api/v2/profile/route-addresses/sync", token)
            .apply { if (simpleOneAuth != null) header("X-SimpleOne-Auth", simpleOneAuth) }
            .post(ByteArray(0).toRequestBody(null)).build()
        execute(request) {
            if (it.code == 403 && it.header("X-SimpleOne-Access") == "denied") throw IOException("Требуется авторизация SimpleOne.")
            decode<CurrentUserResponse>(requireSuccess(it)).user
        }
    }

    override suspend fun updateProfile(token: String, profile: UserProfile): AppUser = withContext(Dispatchers.IO) {
        val request = requestBuilder("/api/v2/profile", token)
            .put(json.encodeToString(profile).toRequestBody(JSON_MEDIA_TYPE)).build()
        execute(request) { decode<CurrentUserResponse>(requireSuccess(it)).user }
    }

    override suspend fun uploadAvatar(token: String, bytes: ByteArray): AppUser = withContext(Dispatchers.IO) {
        val body = AvatarBody(Base64.getEncoder().encodeToString(bytes), "image/jpeg")
        val request = requestBuilder("/api/v2/profile/avatar", token)
            .post(json.encodeToString(body).toRequestBody(JSON_MEDIA_TYPE)).build()
        execute(request) { decode<CurrentUserResponse>(requireSuccess(it)).user }
    }

    override suspend fun deleteAvatar(token: String): AppUser = withContext(Dispatchers.IO) {
        val request = requestBuilder("/api/v2/profile/avatar", token).delete().build()
        execute(request) { decode<CurrentUserResponse>(requireSuccess(it)).user }
    }

    private inline fun <reified Body> post(path: String, body: Body): Request = requestBuilder(path)
        .post(json.encodeToString(body).toRequestBody(JSON_MEDIA_TYPE))
        .build()

    private fun requestBuilder(path: String, token: String? = null): Request.Builder = Request.Builder()
        .url("$origin$path")
        .header("Accept", "application/json")
        .header("Cache-Control", "no-cache")
        .apply {
            deviceHeaders.forEach { (name, value) -> header(name, value) }
            if (token != null) header("Authorization", "Bearer $token")
        }

    private suspend fun <T> execute(request: Request, timeoutSeconds: Long = 45, consume: (Response) -> T): T =
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            call.timeout().timeout(timeoutSeconds, TimeUnit.SECONDS)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, error: IOException) {
                    continuation.resumeWithException(AuthFailure.Network(error))
                }

                override fun onResponse(call: Call, response: Response) {
                    if (!continuation.isActive) {
                        response.close()
                        return
                    }
                    // OkHttp delivers headers before the body. Consume and close the full
                    // response here so neither reading nor decoding suspends the UI thread.
                    try {
                        continuation.resume(response.use(consume))
                    } catch (error: IOException) {
                        continuation.resumeWithException(AuthFailure.Network(error))
                    } catch (error: Exception) {
                        continuation.resumeWithException(error)
                    }
                }
            })
        }

    private fun requireSuccess(response: Response, fallback: String = "Не удалось войти. Попробуйте ещё раз."): String {
        val body = response.body.string()
        if (response.isSuccessful) return body

        val payload = runCatching { json.decodeFromString<ErrorResponse>(body) }.getOrNull()
        when (payload?.error) {
            "USER_BLOCKED" -> throw AuthFailure.AccessRevoked
            "CODE_RECENTLY_SENT" -> throw AuthFailure.Http(
                response.code,
                payload.message ?: "Код уже отправлен. Повторите через минуту.",
            )
            "INVALID_CODE" -> throw AuthFailure.Http(response.code, "Код не подошёл или истёк.")
        }
        throw AuthFailure.Http(
            status = response.code,
            message = payload?.message ?: fallback,
        )
    }

    private inline fun <reified Value> decode(body: String): Value = try {
        json.decodeFromString(body)
    } catch (_: Exception) {
        throw AuthFailure.InvalidResponse
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val defaultJson = Json {
            ignoreUnknownKeys = true
            explicitNulls = false
        }

        private fun defaultClient(): OkHttpClient = appHttpBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(45, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
}

@Serializable
private data class AccountDeletionBody(val confirmationEmail: String)

@Serializable
private data class RequestCodeBody(val email: String)

@Serializable
private data class VerifyCodeBody(val email: String, val code: String)

@Serializable
private data class CurrentUserResponse(val user: AppUser)

@Serializable
private data class AvatarBody(val imageBase64: String, val mimeType: String)

@Serializable
private data class ErrorResponse(
    val error: String? = null,
    val message: String? = null,
)
