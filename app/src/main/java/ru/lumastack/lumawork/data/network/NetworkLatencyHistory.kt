package ru.lumastack.lumawork.data.network

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import okhttp3.HttpUrl
import okhttp3.OkHttpClient

internal const val LatencyWindowMillis = 60_000L
internal const val LatencyIntervalMillis = 5_000L

internal data class LatencyReading(val atMillis: Long, val millis: Double?)

internal fun List<LatencyReading>.withinLatencyWindow(now: Long): List<LatencyReading> =
    filter { now - it.atMillis in 0..LatencyWindowMillis }

internal fun List<LatencyReading>.latencySegments(): List<List<LatencyReading>> = buildList {
    var segment = mutableListOf<LatencyReading>()
    for (reading in this@latencySegments) {
        val previous = segment.lastOrNull()
        if (reading.millis == null || (previous != null && reading.atMillis - previous.atMillis > 8_500L)) {
            if (segment.isNotEmpty()) add(segment)
            segment = mutableListOf()
        }
        if (reading.millis != null) segment.add(reading)
    }
    if (segment.isNotEmpty()) add(segment)
}

internal data class LatencyTarget(val route: ActiveNetworkRoute, val observedSinceMillis: Long)

internal fun NetworkSnapshot.latencyTarget(transport: NetworkTransport): LatencyTarget? {
    if (activeRoute?.transport == NetworkTransport.Vpn) return null
    val tethered = (tethering as? TetheringState.Active)?.interfaces.orEmpty()
    val selected = connections.filter { it.transport == transport }.filterNot { link ->
        transport == NetworkTransport.Ethernet && (link.interfaceName in tethered ||
            ethernet.any { it.name == link.interfaceName && it.carrier == false })
    }
    val link = selected.firstOrNull { it.route != null && it.route == activeRoute } ?: selected.singleOrNull()
    val route = link?.route?.takeIf { it.interfaceName != null && link.canProbeInternet } ?: return null
    return link.observedSinceMillis?.let { LatencyTarget(route, it) }
}

internal fun NetworkCapabilities.allowsInternetProbe(
    links: LinkProperties?, name: String?, systemVpnActive: Boolean = false,
): Boolean =
    name != null && links != null && links.interfaceName == name &&
        !systemVpnActive &&
        hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
        hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
        links.routes.any { it.isDefaultRoute && it.`interface` == name }

internal class LatencyRequestBudget {
    private val attempts = ArrayDeque<Long>()
    private var resumeAt = 0L
    private var lastAttemptAt: Long? = null

    @Synchronized
    fun pauseUntil(whenMillis: Long) {
        resumeAt = maxOf(resumeAt, whenMillis)
    }

    @Synchronized
    fun reserveOrWait(now: Long): Long {
        while (attempts.firstOrNull()?.let { now - it >= LatencyWindowMillis } == true) attempts.removeFirst()
        // The service allows 16 requests per user per minute. A manual test needs eight.
        val budgetTime = if (attempts.size >= 8) attempts.first() + LatencyWindowMillis else now
        val intervalTime = lastAttemptAt?.plus(LatencyIntervalMillis) ?: now
        val waitMillis = maxOf(resumeAt, budgetTime, intervalTime) - now
        if (waitMillis > 0) return waitMillis
        attempts.addLast(now)
        lastAttemptAt = now
        return 0
    }
}

internal suspend fun readLatencyOnce(
    budget: LatencyRequestBudget,
    now: () -> Long,
    request: suspend () -> Double,
): LatencyReading {
    val latency = try {
        request()
    } catch (failure: SpeedTestException) {
        if (failure.reason == SpeedFailure.RateLimited || failure.reason == SpeedFailure.Unauthorized) {
            budget.pauseUntil(now() + LatencyWindowMillis)
        }
        null
    } catch (_: IOException) {
        null
    }
    return LatencyReading(now(), latency)
}

internal class NetworkLatencyHistory(
    private val manager: ConnectivityManager?,
    private val speedTest: NetworkSpeedTest,
    private val budget: LatencyRequestBudget,
) {
    fun readings(target: LatencyTarget, endpoint: HttpUrl, token: String): Flow<LatencyReading?> = flow<LatencyReading?> {
        val network = Network.fromNetworkHandle(target.route.handle)
        val client = OkHttpClient.Builder()
            .socketFactory(network.socketFactory)
            .dns { network.getAllByName(it).toList() }
            .proxy(Proxy.NO_PROXY)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(3, TimeUnit.SECONDS)
            .speedTestTiming()
            .build()
        try {
            while (true) {
                if (!matches(network, target.route)) {
                    emit(null)
                    delay(LatencyIntervalMillis)
                    continue
                }
                val wait = budget.reserveOrWait(SystemClock.elapsedRealtime())
                if (wait > 0) {
                    delay(wait)
                    continue
                }
                val reading = readLatencyOnce(budget, SystemClock::elapsedRealtime) {
                    speedTest.latency(client, endpoint, token)
                }
                emit(reading.takeIf { matches(network, target.route) })
            }
        } finally {
            closeSpeedTestClient(client)
        }
    }.flowOn(Dispatchers.IO)

    private fun matches(network: Network, route: ActiveNetworkRoute): Boolean = runCatching {
        val connectivity = manager ?: return false
        val active = connectivity.activeNetwork ?: return false
        if (connectivity.getNetworkCapabilities(active)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != false) return false
        val capabilities = connectivity.getNetworkCapabilities(network) ?: return false
        capabilities.networkTransport() == route.transport &&
            capabilities.allowsInternetProbe(connectivity.getLinkProperties(network), route.interfaceName)
    }.getOrDefault(false)
}
