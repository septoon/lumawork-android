package ru.lumastack.lumawork.data.network

import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkSpeedTestTest {
    @Test
    fun historyProbeUsesOnlyLatencyAndAcceptsOnlyTheExpectedResponse() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val status = AtomicInteger(204)
        val requested = ConcurrentLinkedQueue<Pair<String, String>>()
        val client = OkHttpClient.Builder().speedTestTiming().build()
        val speedTest = NetworkSpeedTest(null)
        val budget = LatencyRequestBudget()
        server.createContext("/speed/latency") { exchange ->
            exchange.use {
                requested.add(it.requestMethod to it.requestURI.toString())
                it.sendResponseHeaders(status.get(), -1)
            }
        }
        server.start()
        try {
            val endpoint = "http://127.0.0.1:${server.address.port}/speed".toHttpUrl()
            val success = readLatencyOnce(budget, { 1_000 }) { speedTest.latency(client, endpoint, "session") }
            assertTrue(requireNotNull(success.millis) > 0)
            status.set(200)
            val unexpected = readLatencyOnce(budget, { 6_000 }) { speedTest.latency(client, endpoint, "session") }
            assertNull(unexpected.millis)
            assertEquals(List(2) { "GET" to "/speed/latency" }, requested.toList())
        } finally {
            closeSpeedTestClient(client)
            server.stop(0)
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun downloadAndBothUploadsCompleteAndCloseSocketsInTheBackground() = runBlocking {
        val uploads = ConcurrentLinkedQueue<Pair<String?, Int>>()
        val closedOn = CompletableDeferred<Thread>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val executor = Executors.newFixedThreadPool(2)
        val client = OkHttpClient.Builder()
            .socketFactory(TrackingSocketFactory(closedOn))
            .speedTestTiming()
            .build()
        server.executor = executor
        server.createContext("/speed/latency") { exchange ->
            exchange.use { it.sendResponseHeaders(204, -1) }
        }
        server.createContext("/speed/download") { exchange ->
            exchange.use {
                it.sendResponseHeaders(200, 4_000_000)
                it.responseBody.write(ByteArray(4_000_000))
            }
        }
        server.createContext("/speed/upload") { exchange ->
            exchange.use {
                val count = it.requestBody.transferTo(java.io.OutputStream.nullOutputStream()).toInt()
                uploads.add(it.requestHeaders.getFirst("Content-Length") to count)
                it.sendResponseHeaders(204, -1)
            }
        }
        server.start()
        try {
            val result = NetworkSpeedTest(null).perform(
                client, "http://127.0.0.1:${server.address.port}/speed".toHttpUrl(), "fixture-session",
            ) {}
            assertEquals(listOf("2000000" to 2_000_000, "2000000" to 2_000_000), uploads.toList())
            assertTrue(requireNotNull(result.downloadMbps) > 0)
            assertTrue(requireNotNull(result.uploadMbps) > 0)
            assertTrue(client.connectionPool.idleConnectionCount() > 0)

            val caller = Thread.currentThread()
            closeSpeedTestClient(client)
            assertNotSame(caller, withTimeout(5_000) { closedOn.await() })
            assertEquals(0, client.connectionPool.connectionCount())
        } finally {
            closeSpeedTestClient(client)
            server.stop(0)
            executor.shutdownNow()
            client.dispatcher.executorService.shutdown()
        }
    }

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
    fun uploadFailureKeepsTheHttpStatusForDiagnostics() {
        val rejected = assertThrows(SpeedTestException::class.java) {
            requireSpeedResponse(SpeedPhase.Upload, 413, 0, 2_000_000)
        }
        assertEquals(SpeedFailure.InvalidResponse, rejected.reason)
        assertEquals(413, rejected.httpStatus)

        val limited = assertThrows(SpeedTestException::class.java) {
            requireSpeedResponse(SpeedPhase.Upload, 429, 0, 2_000_000)
        }
        assertEquals(SpeedFailure.RateLimited, limited.reason)
        assertEquals(429, limited.httpStatus)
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

    private class TrackingSocketFactory(private val closedOn: CompletableDeferred<Thread>) : SocketFactory() {
        override fun createSocket(): Socket = object : Socket() {
            override fun close() {
                closedOn.complete(Thread.currentThread())
                super.close()
            }
        }

        override fun createSocket(host: String, port: Int) = Socket(host, port)
        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int) =
            Socket(host, port, localHost, localPort)
        override fun createSocket(host: InetAddress, port: Int) = Socket(host, port)
        override fun createSocket(host: InetAddress, port: Int, localHost: InetAddress, localPort: Int) =
            Socket(host, port, localHost, localPort)
    }
}
