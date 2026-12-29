package ru.lumastack.lumawork.ui.requests

import android.content.Context
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import ru.lumastack.lumawork.BuildConfig
import ru.lumastack.lumawork.appHttpBuilder

internal object CallService {
    private val client by lazy { appHttpBuilder().followRedirects(false).followSslRedirects(false).build() }
    private const val key = "calls.config.v1"
    private fun store(context: Context) = context.getSharedPreferences("calls", Context.MODE_PRIVATE)

    fun cached(context: Context) = store(context).getString(key, null)?.let(CallSettings::decode)

    fun request(token: String, admin: Boolean, command: String = ""): Pair<Int, String> {
        val path = if (admin) "/api/v2/admin/calls" else "/api/v2/calls"
        val request = Request.Builder().url(BuildConfig.API_ORIGIN.trimEnd('/') + path)
            .header("X-LumaWork-Device-Platform", "Android").header("Cache-Control", "no-store")
            .header("Authorization", "Bearer $token")
        if (command.isNotEmpty()) request.post(command.toRequestBody("application/json".toMediaType()))
        return client.newCall(request.build()).execute().use {
            it.code to if (it.isSuccessful) it.body.string() else ""
        }
    }

    suspend fun refresh(context: Context, token: String): CallSettings? = withContext(Dispatchers.IO) {
        val text = try { request(token, false).second } catch (_: java.io.IOException) { "" }
        val value = CallSettings.decode(text)
        synchronized(this@CallService) {
            val previous = cached(context)
            if (value != null && value.version > (previous?.version ?: -1L)) {
                store(context).edit().putString(key, text).apply()
                value
            } else previous
        }
    }
}

// Only the bundled, offline document can use the two fixed API operations.
private class CallBridge(private val token: String, private val context: Context) {
    @JavascriptInterface fun exchange(command: String): String {
        return try {
            val (status, body) = CallService.request(token, true, command)
            if (status == 200 && command.isNotEmpty()) {
                kotlinx.coroutines.runBlocking { CallService.refresh(context, token) }
            }
            if (status == 200) body else JSONObject().put("status", status).toString()
        } catch (_: java.io.IOException) {
            """{"status":0}"""
        }
    }
}

@Suppress("SetJavaScriptEnabled")
@Composable
internal fun CallEditor(token: String, modifier: Modifier) {
    androidx.compose.runtime.key(token) {
        AndroidView(modifier = modifier, factory = { context ->
            WebView(context).apply {
                settings.javaScriptEnabled = true
                settings.allowContentAccess = false
                settings.allowFileAccess = false
                settings.blockNetworkLoads = true
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: android.webkit.WebResourceRequest) = true
                }
                addJavascriptInterface(CallBridge(token, context.applicationContext), "Calls")
                val html = context.assets.open("CallEditor.html").bufferedReader().use { it.readText() }
                loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
            }
        }, onRelease = { it.removeJavascriptInterface("Calls"); it.destroy() })
    }
}
