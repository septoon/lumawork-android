package ru.lumastack.lumawork.data.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EthernetClientTest {
    private val ethernet = NetworkProperties(
        addresses = listOf(InterfaceAddress("192.168.40.8", 24, true), InterfaceAddress("fd00::8", 64, false)),
        gateways = listOf("192.168.40.1"),
        dnsServers = listOf("192.168.40.53"),
        dhcpServer = "192.168.40.1",
    )

    @Test
    fun ethernetIsIndependentOfThePhoneDefaultWifiNetwork() {
        val snapshot = NetworkSnapshot(
            transport = NetworkTransport.Wifi,
            defaultProperties = NetworkProperties(
                addresses = listOf(InterfaceAddress("192.168.10.7", 24, true)),
                gateways = listOf("192.168.10.1"),
            ),
            ethernet = listOf(EthernetInterface("eth0", clientProperties = ethernet, macAddress = "AA:01:02:03:04:05")),
        )
        val link = snapshot.ethernetClients.single()
        assertEquals(ethernet, link.clientProperties)
        assertEquals("AA:01:02:03:04:05", link.macAddress)
    }

    @Test
    fun waitingForAnAddressDoesNotReuseKernelOrDefaultNetworkValues() {
        val snapshot = NetworkSnapshot(
            transport = NetworkTransport.Cellular,
            defaultProperties = ethernet,
            ethernet = listOf(EthernetInterface("eth0", carrier = true, properties = ethernet)),
        )
        val link = snapshot.ethernetClients.single()
        assertNull(link.clientProperties)
        assertNull(link.macAddress)
    }

    @Test
    fun aPluggedAdapterCanShowWaitingBeforeAndroidNamesItsInterface() {
        val snapshot = NetworkSnapshot(
            usbAdapters = listOf(UsbEthernetAdapter("Adapter", "0BDA:8153", "Realtek", emptySet())),
        )
        assertTrue(snapshot.awaitingEthernetClient)
        assertFalse(snapshot.copy(tethering = TetheringState.Active(setOf("eth0"))).awaitingEthernetClient)
        assertFalse(NetworkSnapshot().awaitingEthernetClient)
    }

    @Test
    fun lostNetworkOrCableDoesNotExposeStaleClientAddresses() {
        val link = EthernetInterface("eth0", carrier = true, clientProperties = ethernet)
        val snapshot = NetworkSnapshot(ethernet = listOf(link))
        assertTrue(snapshot.copy(ethernet = emptyList()).ethernetClients.isEmpty())
        assertTrue(snapshot.copy(ethernet = listOf(link.copy(carrier = false))).ethernetClients.isEmpty())
    }

    @Test
    fun aTetheringInterfaceDoesNotAppearAmongClientInterfaces() {
        val snapshot = NetworkSnapshot(
            tethering = TetheringState.Active(setOf("eth0")),
            ethernet = listOf(
                EthernetInterface("eth0", carrier = true, clientProperties = ethernet),
                EthernetInterface("eth1", carrier = true, clientProperties = ethernet),
            ),
        )
        assertEquals(listOf("eth1"), snapshot.ethernetClients.map { it.name })
    }

    @Test
    fun macDiscardsMissingAddressesAndSystemPlaceholders() {
        assertNull(ethernetMacAddress(null))
        assertNull(ethernetMacAddress(byteArrayOf()))
        assertNull(ethernetMacAddress(ByteArray(6)))
        assertNull(ethernetMacAddress(byteArrayOf(2, 0, 0, 0, 0, 0)))
        assertNull(ethernetMacAddress(ByteArray(6) { -1 }))
        assertEquals("02:12:34:56:78:90", ethernetMacAddress(byteArrayOf(2, 18, 52, 86, 120, -112)))
    }
}
