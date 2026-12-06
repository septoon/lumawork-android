package ru.lumastack.lumawork.data.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkSpeedTestTest {
    @Test
    fun endpointNeedsExplicitHttpsWithoutCredentialsOrQuery() {
        assertNull(speedTestEndpoint(""))
        assertNull(speedTestEndpoint("http://speed.example.test"))
        assertNull(speedTestEndpoint("https://a:b@speed.example.test"))
        assertNull(speedTestEndpoint("https://speed.example.test?key=value"))
        assertNull(speedTestEndpoint("https://speed.example.test#fragment"))
        assertEquals("https://speed.example.test/measure/", speedTestEndpoint(" https://speed.example.test/measure/ ").toString())
    }

    @Test
    fun requestUsesTheConfiguredServiceAndCurrentBearerToken() {
        val base = requireNotNull(speedTestEndpoint("https://speed.example.test/measure/"))
        val latency = speedTestRequest(base, "session-token", SpeedPhase.Latency, 0).build()
        val download = speedTestRequest(base, "session-token", SpeedPhase.Download, 4_000_000).build()
        assertEquals("/measure/latency", latency.url.encodedPath)
        assertNull(latency.url.query)
        assertEquals("Bearer session-token", download.header("Authorization"))
        assertEquals("identity", download.header("Accept-Encoding"))
        assertEquals("/measure/download", download.url.encodedPath)
        assertEquals("4000000", download.url.queryParameter("bytes"))
        val upload = speedTestRequest(base, "session-token", SpeedPhase.Upload, 2_000_000).build()
        assertEquals("POST", upload.method)
        assertEquals("/measure/upload", upload.url.encodedPath)
        assertEquals("2000000", upload.url.queryParameter("bytes"))
        assertEquals(2_000_000L, upload.body?.contentLength())
    }

    @Test
    fun contractRejectsRedirectsTruncationAndExpiredSessions() {
        requireSpeedResponse(SpeedPhase.Download, 200, 4_000_000, 4_000_000)
        requireSpeedResponse(SpeedPhase.Upload, 204, 0, 2_000_000)
        assertFailure(SpeedFailure.InvalidResponse) { requireSpeedResponse(SpeedPhase.Download, 200, 3_000_000, 4_000_000) }
        assertFailure(SpeedFailure.InvalidResponse) { requireSpeedResponse(SpeedPhase.Latency, 307, 0, 0) }
        assertFailure(SpeedFailure.Unauthorized) { requireSpeedResponse(SpeedPhase.Latency, 401, 0, 0) }
        assertFailure(SpeedFailure.RateLimited) { requireSpeedResponse(SpeedPhase.Latency, 503, 0, 0) }
    }

    @Test
    fun twoParallelTransfersUseTheirCombinedTimeWindow() {
        val samples = listOf(SpeedSample(100L, 1_000_000_100L), SpeedSample(100_000_100L, 2_000_000_100L))
        assertEquals(32.0, speedRate(8_000_000, samples), 0.0001)
        assertFailure(SpeedFailure.InvalidResponse) { speedRate(1, listOf(SpeedSample(9, 9))) }
    }

    @Test
    fun liveSpeedAppearsOnlyOnceEnoughRealBytesAndTimeHavePassed() {
        val values = mutableListOf<Double>()
        val meter = TransferMeter(values::add)
        val start = 1_000_000_000L
        meter.record(0, start, start + 1_000_000_000L)
        meter.record(65_536, start, start + 100_000_000L)
        meter.record(65_536, start, start + 200_000_000L)
        assertTrue(values.isEmpty())
        meter.record(131_072, start, start + 400_000_000L)
        assertEquals(5.24288, values.single(), 0.00001)
        meter.record(131_072, start, start + 410_000_000L)
        assertEquals(1, values.size)
    }

    private fun assertFailure(expected: SpeedFailure, action: () -> Unit) {
        assertEquals(expected, assertThrows(SpeedTestException::class.java) { action() }.reason)
    }
}
