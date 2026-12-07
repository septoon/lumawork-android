package ru.lumastack.lumawork.data.network

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import java.io.IOException
import java.net.Proxy
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.Callback
import okhttp3.EventListener
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink

internal enum class SpeedPhase { Latency, Download, Upload }

internal enum class SpeedFailure {
    RouteChanged, NoConnection, Timeout, Unauthorized, RateLimited, InvalidResponse,
}

internal class SpeedTestException(val reason: SpeedFailure, val httpStatus: Int? = null) : IOException()

internal data class SpeedProgress(
    val phase: SpeedPhase? = null,
    val liveMbps: Double? = null,
    val transport: NetworkTransport? = null,
    val latencyMs: Double? = null,
    val downloadMbps: Double? = null,
    val uploadMbps: Double? = null,
    val failure: SpeedFailure? = null,
    val cancelled: Boolean = false,
)

internal fun speedTestEndpoint(address: String): HttpUrl? = address.trim().toHttpUrlOrNull()?.takeIf {
    it.isHttps && it.username.isEmpty() && it.password.isEmpty() && it.query == null && it.fragment == null
}

internal fun OkHttpClient.Builder.speedTestTiming(): OkHttpClient.Builder =
    eventListenerFactory { call -> call.request().tag(SpeedTiming::class.java) ?: EventListener.NONE }

internal suspend fun closeSpeedTestClient(client: OkHttpClient) = withContext(NonCancellable + Dispatchers.IO) {
    // Closing a pooled TLS connection can write to the socket.
    client.dispatcher.cancelAll()
    client.connectionPool.evictAll()
}

internal fun speedTestRequest(
    endpoint: HttpUrl,
    token: String,
    phase: SpeedPhase,
    bytes: Int,
    meter: TransferMeter? = null,
): Request.Builder {
    val url = endpoint.newBuilder().addPathSegment(phase.name.lowercase())
        .apply { if (phase != SpeedPhase.Latency) addQueryParameter("bytes", bytes.toString()) }.build()
    return Request.Builder().url(url)
        .header("Authorization", "Bearer $token")
        .header("Cache-Control", "no-cache")
        .header("Accept-Encoding", "identity")
        .apply { if (phase == SpeedPhase.Upload) post(SpeedBody(bytes, meter)) }
}

internal fun requireSpeedResponse(phase: SpeedPhase, status: Int, contentLength: Long, bytes: Int) {
    when (status) {
        401, 403 -> throw SpeedTestException(SpeedFailure.Unauthorized, status)
        429, 503 -> throw SpeedTestException(SpeedFailure.RateLimited, status)
    }
    val expected = if (phase == SpeedPhase.Download) 200 else 204
    if (status != expected || (phase == SpeedPhase.Download && contentLength != bytes.toLong())) {
        throw SpeedTestException(SpeedFailure.InvalidResponse, status)
    }
}

internal data class SpeedSample(val start: Long, val end: Long) {
    val durationNanos: Long get() = end - start
}

internal fun speedRate(bytes: Int, samples: List<SpeedSample>): Double {
    if (samples.isEmpty() || samples.any { it.durationNanos <= 0 }) throw SpeedTestException(SpeedFailure.InvalidResponse)
    val elapsed = samples.maxOf { it.end } - samples.minOf { it.start }
    return bytes.toDouble() * 8_000 / elapsed
}

internal class TransferMeter(private val publish: (Double) -> Unit) {
    private var bytes = 0L
    private var start: Long? = null
    private var lastUpdate: Long? = null

    @Synchronized
    fun record(count: Int, began: Long, now: Long) {
        if (count <= 0) return
        bytes += count
        val first = minOf(start ?: began, began)
        start = first
        val elapsed = now - first
        if (elapsed >= 300_000_000 && bytes >= 131_072 && (lastUpdate?.let { now - it >= 150_000_000 } != false)) {
            lastUpdate = now
            publish(bytes * 8_000.0 / elapsed)
        }
    }
}

internal class NetworkSpeedTest(private val manager: ConnectivityManager?) {
    suspend fun latency(client: OkHttpClient, endpoint: HttpUrl, token: String): Double =
        sample(client, endpoint, token, SpeedPhase.Latency, 0).durationNanos / 1_000_000.0

    suspend fun measure(
        route: ActiveNetworkRoute,
        endpoint: HttpUrl,
        token: String,
        onProgress: (SpeedProgress) -> Unit,
    ): SpeedProgress = supervisorScope {
        val networks = manager ?: throw SpeedTestException(SpeedFailure.NoConnection)
        val network = networks.activeNetwork?.takeIf { it.networkHandle == route.handle }
            ?: throw SpeedTestException(SpeedFailure.RouteChanged)
        val capabilities = networks.getNetworkCapabilities(network) ?: throw SpeedTestException(SpeedFailure.NoConnection)
        val wasValidated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        if (capabilities.networkTransport() != route.transport || !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
            throw SpeedTestException(SpeedFailure.RouteChanged)
        }
        val client = OkHttpClient.Builder()
            .socketFactory(network.socketFactory)
            .dns { network.getAllByName(it).toList() }
            .proxy(Proxy.NO_PROXY)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .writeTimeout(8, TimeUnit.SECONDS)
            .callTimeout(12, TimeUnit.SECONDS)
            .speedTestTiming()
            .build()
        var phase = SpeedPhase.Latency
        val run = async(start = CoroutineStart.LAZY) {
            withTimeout(30_000) {
                perform(client, endpoint, token) { progress ->
                    if (progress.liveMbps == null) phase = requireNotNull(progress.phase)
                    onProgress(progress)
                }
            }
        }
        val observer = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(current: Network) {
                if (current != network) run.cancel(RouteChanged())
            }

            override fun onLost(current: Network) {
                if (current == network) run.cancel(RouteChanged())
            }

            override fun onCapabilitiesChanged(current: Network, caps: NetworkCapabilities) {
                if (current == network && (caps.networkTransport() != route.transport ||
                        !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                        (wasValidated && !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)))) {
                    run.cancel(RouteChanged())
                }
            }

            override fun onLinkPropertiesChanged(current: Network, properties: LinkProperties) {
                if (current == network && route.interfaceName != null && properties.interfaceName != route.interfaceName) {
                    run.cancel(RouteChanged())
                }
            }
        }
        var registered = false
        try {
            networks.registerDefaultNetworkCallback(observer)
            registered = true
            if (networks.activeNetwork != network) throw SpeedTestException(SpeedFailure.RouteChanged)
            val result = run.await()
            val current = networks.getNetworkCapabilities(network)
            if (networks.activeNetwork != network || current?.networkTransport() != route.transport ||
                (wasValidated && !current.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))) {
                throw SpeedTestException(SpeedFailure.RouteChanged)
            }
            result
        } catch (_: RouteChanged) {
            throw reportSpeedFailure(phase, SpeedTestException(SpeedFailure.RouteChanged))
        } catch (error: TimeoutCancellationException) {
            throw reportSpeedFailure(phase, SpeedTestException(SpeedFailure.Timeout), error)
        } catch (error: SocketTimeoutException) {
            throw reportSpeedFailure(phase, SpeedTestException(SpeedFailure.Timeout), error)
        } catch (failure: SpeedTestException) {
            throw reportSpeedFailure(phase, failure)
        } catch (error: IOException) {
            val reason = if (networks.activeNetwork == network) SpeedFailure.NoConnection else SpeedFailure.RouteChanged
            throw reportSpeedFailure(phase, SpeedTestException(reason), error)
        } finally {
            run.cancel()
            if (registered) runCatching { networks.unregisterNetworkCallback(observer) }
            closeSpeedTestClient(client)
        }
    }

    internal suspend fun perform(
        client: OkHttpClient,
        endpoint: HttpUrl,
        token: String,
        onProgress: (SpeedProgress) -> Unit,
    ): SpeedProgress {
        onProgress(SpeedProgress(phase = SpeedPhase.Latency))
        sample(client, endpoint, token, SpeedPhase.Latency, 0)
        val latencies = List(3) { sample(client, endpoint, token, SpeedPhase.Latency, 0).durationNanos / 1_000_000.0 }
        val latency = latencies.sorted()[1]
        val downloading = SpeedProgress(phase = SpeedPhase.Download, latencyMs = latency)
        onProgress(downloading)
        val down = transfer(client, endpoint, token, downloading, 4_000_000, onProgress)
        val uploading = SpeedProgress(phase = SpeedPhase.Upload, latencyMs = latency, downloadMbps = down)
        onProgress(uploading)
        val up = transfer(client, endpoint, token, uploading, 2_000_000, onProgress)
        return SpeedProgress(latencyMs = latency, downloadMbps = down, uploadMbps = up)
    }

    private suspend fun transfer(
        client: OkHttpClient,
        endpoint: HttpUrl,
        token: String,
        progress: SpeedProgress,
        bytes: Int,
        onProgress: (SpeedProgress) -> Unit,
    ): Double = coroutineScope {
        val phase = requireNotNull(progress.phase)
        val meter = TransferMeter { onProgress(progress.copy(liveMbps = it)) }
        val first = async { sample(client, endpoint, token, phase, bytes, meter) }
        val second = async { sample(client, endpoint, token, phase, bytes, meter) }
        speedRate(bytes * 2, listOf(first.await(), second.await()))
    }

    private suspend fun sample(
        client: OkHttpClient,
        endpoint: HttpUrl,
        token: String,
        phase: SpeedPhase,
        bytes: Int,
        meter: TransferMeter? = null,
    ): SpeedSample = suspendCancellableCoroutine { continuation ->
        val timing = SpeedTiming()
        val request = speedTestRequest(endpoint, token, phase, bytes, meter).tag(SpeedTiming::class.java, timing).build()
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { continuation.resumeWith(Result.failure(e)) }

            override fun onResponse(call: Call, response: Response) {
                continuation.resumeWith(runCatching {
                    response.use {
                        requireSpeedResponse(phase, it.code, it.body.contentLength(), bytes)
                        if (it.header("Content-Encoding")?.equals("identity", ignoreCase = true) == false) {
                            throw SpeedTestException(SpeedFailure.InvalidResponse)
                        }
                        val expected = if (phase == SpeedPhase.Download) bytes else 0
                        val input = it.body.byteStream()
                        val buffer = ByteArray(32_768)
                        var read = 0
                        while (read <= expected) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            read += count
                            if (read > expected) throw SpeedTestException(SpeedFailure.InvalidResponse)
                            if (phase == SpeedPhase.Download) meter?.record(count, timing.responseStart, System.nanoTime())
                        }
                        if (read != expected || (phase == SpeedPhase.Upload && timing.uploaded != bytes.toLong())) {
                            throw SpeedTestException(SpeedFailure.InvalidResponse)
                        }
                        val result = if (phase == SpeedPhase.Download) SpeedSample(timing.responseStart, System.nanoTime())
                        else SpeedSample(timing.requestStart, timing.responseStart)
                        if (result.start == 0L || result.durationNanos <= 0) throw SpeedTestException(SpeedFailure.InvalidResponse)
                        result
                    }
                })
            }
        })
    }

    private class RouteChanged : CancellationException()
}

private fun reportSpeedFailure(phase: SpeedPhase, failure: SpeedTestException, error: Exception? = null): SpeedTestException {
    val status = failure.httpStatus?.let { " http=$it" }.orEmpty()
    val kind = error?.let { " exception=${it.javaClass.simpleName}" }.orEmpty()
    Log.w("NetworkSpeedTest", "phase=$phase reason=${failure.reason}$status$kind")
    return failure
}

private class SpeedTiming : EventListener() {
    var requestStart = 0L
        private set
    var responseStart = 0L
        private set
    var uploaded = 0L
        private set

    override fun requestHeadersStart(call: Call) { requestStart = System.nanoTime() }
    override fun responseHeadersStart(call: Call) { responseStart = System.nanoTime() }
    override fun requestBodyEnd(call: Call, byteCount: Long) { uploaded = byteCount }
}

private class SpeedBody(private val size: Int, private val meter: TransferMeter?) : RequestBody() {
    override fun contentType() = "application/octet-stream".toMediaType()
    override fun contentLength() = size.toLong()
    override fun isOneShot() = true

    override fun writeTo(sink: BufferedSink) {
        val payload = ByteArray(32_768)
        val started = System.nanoTime()
        var remaining = size
        while (remaining > 0) {
            val count = minOf(remaining, payload.size)
            sink.write(payload, 0, count)
            sink.flush()
            meter?.record(count, started, System.nanoTime())
            remaining -= count
        }
    }
}
