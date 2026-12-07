package ru.lumastack.lumawork.data.network

import java.net.SocketTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkLatencyHistoryTest {
    @Test
    fun `history expires at 60 seconds and both failed and skipped checks break the line`() {
        val readings = listOf(LatencyReading(0, 10.0), LatencyReading(5_000, 12.0), LatencyReading(10_000, null),
            LatencyReading(15_000, 14.0), LatencyReading(25_000, 13.0), LatencyReading(30_000, 12.0))
        val window = readings.withinLatencyWindow(60_001)
        assertEquals(readings.drop(1), window)
        assertEquals(listOf(listOf(readings[1]), listOf(readings[3]), readings.takeLast(2)), window.latencySegments())
        assertTrue(readings.withinLatencyWindow(90_001).isEmpty())
    }

    @Test
    fun `a selected network only receives its own confirmed target`() {
        val wifi = connection(11, NetworkTransport.Wifi, "wlan0")
        val mobile = connection(22, NetworkTransport.Cellular, "rmnet0")
        val wired = connection(33, NetworkTransport.Ethernet, "eth0")
        val snapshot = NetworkSnapshot(connections = listOf(wifi, mobile, wired), activeRoute = wifi.route)
            .withConnectionTimes(NetworkSnapshot(), 1_000)
        assertEquals(wifi.route, snapshot.latencyTarget(NetworkTransport.Wifi)?.route)
        assertEquals(mobile.route, snapshot.latencyTarget(NetworkTransport.Cellular)?.route)
        assertEquals(wired.route, snapshot.latencyTarget(NetworkTransport.Ethernet)?.route)
        assertNull(snapshot.copy(ethernet = listOf(EthernetInterface("eth0", carrier = false)))
            .latencyTarget(NetworkTransport.Ethernet))
        assertNull(snapshot.copy(activeRoute = ActiveNetworkRoute(44, NetworkTransport.Vpn, "tun0"))
            .latencyTarget(NetworkTransport.Wifi))
        assertNull(snapshot.copy(connections = listOf(wifi, wired.copy(canProbeInternet = false)))
            .latencyTarget(NetworkTransport.Ethernet))
        assertNull(snapshot.copy(connections = listOf(wired, connection(55, NetworkTransport.Ethernet, "eth1")))
            .withConnectionTimes(snapshot, 2_000).latencyTarget(NetworkTransport.Ethernet))
    }

    @Test
    fun `the discovery time survives updates and restarts on a new network or a reattached cable`() {
        val wifi = connection(11, NetworkTransport.Wifi, "wlan0")
        val wired = EthernetInterface("eth0", carrier = true)
        val first = NetworkSnapshot(connections = listOf(wifi), ethernet = listOf(wired))
            .withConnectionTimes(NetworkSnapshot(), 5_000)
        val update = first.copy(connections = listOf(wifi.copy(internet = InternetState.Validated)))
            .withConnectionTimes(first, 9_000)
        assertEquals(5_000L, update.connections.single().observedSinceMillis)
        assertEquals(5_000L, update.ethernet.single().observedSinceMillis)
        val lost = update.copy(connections = emptyList(), ethernet = listOf(wired.copy(carrier = false)))
            .withConnectionTimes(update, 10_000)
        assertNull(lost.ethernet.single().observedSinceMillis)
        val restored = lost.copy(connections = listOf(connection(22, NetworkTransport.Wifi, "wlan0")), ethernet = listOf(wired))
            .withConnectionTimes(lost, 12_000)
        assertEquals(12_000L, restored.latencyTarget(NetworkTransport.Wifi)?.observedSinceMillis)
        assertEquals(12_000L, restored.ethernet.single().observedSinceMillis)
        assertNotEquals(update.latencyTarget(NetworkTransport.Wifi), restored.latencyTarget(NetworkTransport.Wifi))
    }

    @Test
    fun `interval and shared limit leave room for the manual speed test even after switching tiles`() {
        val budget = LatencyRequestBudget()
        assertEquals(0L, budget.reserveOrWait(0))
        assertEquals(4_000L, budget.reserveOrWait(1_000))
        for (now in 5_000L..35_000L step 5_000) assertEquals(0L, budget.reserveOrWait(now))
        assertEquals(20_000L, budget.reserveOrWait(40_000))
        assertEquals(0L, budget.reserveOrWait(60_000))
        budget.pauseUntil(121_000)
        assertEquals(56_000L, budget.reserveOrWait(65_000))
        assertEquals(0L, budget.reserveOrWait(121_000))
    }

    @Test
    fun `timeout and HTTP errors leave gaps and rate limiting pauses requests`() = runBlocking {
        val budget = LatencyRequestBudget()
        assertEquals(LatencyReading(1_000, 11.5), readLatencyOnce(budget, { 1_000 }) { 11.5 })
        assertNull(readLatencyOnce(budget, { 6_000 }) { throw SocketTimeoutException() }.millis)
        assertNull(readLatencyOnce(budget, { 11_000 }) { throw SpeedTestException(SpeedFailure.InvalidResponse, 502) }.millis)
        assertNull(readLatencyOnce(budget, { 16_000 }) { throw SpeedTestException(SpeedFailure.RateLimited, 429) }.millis)
        assertEquals(55_000L, budget.reserveOrWait(21_000))
        val cancelled = runCatching { readLatencyOnce(budget, { 22_000 }) { throw CancellationException() } }.exceptionOrNull()
        assertTrue(cancelled is CancellationException)
    }

    @Test
    fun `operator must be a name supplied by the radio`() {
        assertEquals("Волна мобайл", operatorDisplayName("  Волна мобайл  "))
        assertNull(operatorDisplayName("250 32"))
        assertNull(operatorDisplayName(""))
        assertNull(operatorDisplayName(null))
    }

    private fun connection(handle: Long, transport: NetworkTransport, name: String) =
        NetworkConnection(transport, name, InternetState.Unvalidated,
            route = ActiveNetworkRoute(handle, transport, name), canProbeInternet = true)
}
