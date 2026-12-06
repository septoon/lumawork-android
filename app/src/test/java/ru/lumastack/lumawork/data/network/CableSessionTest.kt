package ru.lumastack.lumawork.data.network

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import org.junit.Assert.*
import org.junit.Test

class CableSessionTest {
    private val endpoint = CableEndpoint("eth0", parseCableIpv4("192.168.50.1")!!, 24)
    private val peer = parseCableIpv4("192.168.50.2")!!
    private val stranger = parseCableIpv4("192.168.50.3")!!
    private val file = CableFile("chosen", "test", File("test"), 4)
    private var clock = 0L

    private fun session() = CableSession(CableMode.Files, endpoint, listOf(file)) { clock }
    private fun pair(session: CableSession) = session.pair(peer, session.pairingCode()!!)!!

    @Test fun localPermissionIsRequiredOnlyOnTheProtectedPlatform() {
        assertTrue(cablePermissionAvailable(36, false))
        assertFalse(cablePermissionAvailable(37, false))
        assertTrue(cablePermissionAvailable(37, true))
    }

    @Test fun refusesExternalAndBroadcastAddresses() {
        assertTrue(endpoint.permitsPeer(peer))
        assertFalse(endpoint.permitsPeer(InetAddress.getByName("192.168.51.2")))
        assertFalse(endpoint.permitsPeer(InetAddress.getByName("192.168.50.255")))
        assertFalse(endpoint.permitsPeer(InetAddress.getByName("192.168.50.0")))
    }

    @Test fun expiredOrExhaustedCodeStopsTheUnpairedSession() {
        val expired = session()
        val code = expired.pairingCode()!!
        clock += CABLE_CODE_LIFETIME
        assertNull(expired.pair(peer, code))
        assertFalse(expired.alive())
        val exhausted = session()
        repeat(5) { assertNull(exhausted.pair(peer, "000000")) }
        assertNull(exhausted.pairingCode())
        assertFalse(exhausted.alive())
    }

    @Test fun authenticatedPeerCanOnlyGetTheSelectedFileUntilStopped() {
        val session = session()
        val token = pair(session)
        assertNull(session.pair(peer, "000000"))
        assertEquals(file, session.download(peer, token, "chosen"))
        assertNull(session.download(peer, token, "another"))
        assertNull(session.download(stranger, token, "chosen"))
        session.stop()
        assertNull(session.download(peer, token, "chosen"))
        assertFalse(session.alive())
    }

    @Test fun uploadRequiresSeparateApprovalAndInterruptedCopyIsRejected() {
        val session = session()
        val token = pair(session)
        val offer = session.offer(peer, token, "sample.txt", 4)!!
        assertNull(session.beginUpload(peer, token, offer.id, 4))
        assertTrue(session.decide(offer.id, approve = true))
        assertNull(session.beginUpload(peer, token, offer.id, 3))
        assertNotNull(session.beginUpload(peer, token, offer.id, 4))
        assertThrows(IOException::class.java) {
            copyCableBytes(ByteArrayInputStream(byteArrayOf(1, 2)), ByteArrayOutputStream(), 4, CABLE_FILE_LIMIT)
        }
        assertFalse(session.finishUpload(offer.id, complete = false))
        assertFalse(session.state.value.received)
    }

    @Test fun aStoppedTransferDoesNotReadOrWriteMoreBytes() {
        val session = session()
        pair(session)
        session.stop()
        val output = ByteArrayOutputStream()
        assertThrows(IOException::class.java) {
            copyCableBytes(ByteArrayInputStream(byteArrayOf(1, 2)), output, 2, CABLE_FILE_LIMIT, session::alive)
        }
        assertEquals(0, output.size())
    }
}
