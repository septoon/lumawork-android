package ru.lumastack.lumawork.ui.network

import android.net.wifi.ScanResult
import android.net.wifi.WifiInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.lumastack.lumawork.data.network.ActiveNetworkRoute
import ru.lumastack.lumawork.data.network.EthernetInterface
import ru.lumastack.lumawork.data.network.InterfaceAddress
import ru.lumastack.lumawork.data.network.InternetState
import ru.lumastack.lumawork.data.network.NetworkConnection
import ru.lumastack.lumawork.data.network.NetworkProperties
import ru.lumastack.lumawork.data.network.NetworkSnapshot
import ru.lumastack.lumawork.data.network.NetworkTransport
import ru.lumastack.lumawork.data.network.TetheringState
import ru.lumastack.lumawork.data.network.WifiConnectionDetails
import ru.lumastack.lumawork.data.network.WifiSignal

class NetworkPresentationTest {
    @Test
    fun `Wi-Fi detail labels distinguish router link rates and hide unknown codes`() {
        val wifi = WifiConnectionDetails(standard = ScanResult.WIFI_STANDARD_11AX, security = WifiInfo.SECURITY_TYPE_UNKNOWN,
            frequencyMhz = 5180, channel = 36, receiveMbps = 433, transmitMbps = 390)
        val summary = wifi.summaryFields().toMap()
        assertEquals("Wi‑Fi 6", summary["Стандарт связи"])
        assertEquals("5 ГГц", summary["Диапазон"])
        assertEquals("36", summary["Канал"])
        assertTrue("Защита сети" !in summary)
        val details = NetworkConnection(NetworkTransport.Wifi, "wlan0", InternetState.Validated, wifi = wifi)
            .detailFields().toMap()
        assertEquals("433 Мбит/с", details["Приём от роутера"])
        assertEquals("390 Мбит/с", details["Передача к роутеру"])
        assertTrue("Ширина канала точки доступа" !in details)
    }

    @Test
    fun `Wi-Fi assessment separates measured signal from confirmed internet`() {
        val link = NetworkConnection(NetworkTransport.Wifi, "wlan0", InternetState.Unvalidated,
            wifi = WifiConnectionDetails(signal = WifiSignal.Strong))
        assertEquals("Сильный сигнал Wi‑Fi", link.assessment()?.title)
        assertEquals(AssessmentTone.Positive, link.assessment()?.tone)
        assertEquals(link.assessment(), link.copy(internet = InternetState.Validated).assessment())
        assertEquals(link.assessment(), link.copy(internet = InternetState.CaptivePortal).assessment())
        val wired = NetworkConnection(NetworkTransport.Ethernet, "eth0", InternetState.Validated, observedSinceMillis = 1)
        assertEquals("Проводное подключение обнаружено", wired.assessment()?.title)
    }
    @Test
    fun `initial diagnostics follow the active route and respect a manual selection`() {
        val snapshot = NetworkSnapshot(activeRoute = ActiveNetworkRoute(1, NetworkTransport.Cellular, "rmnet0"))
        assertEquals(NetworkTransport.Cellular, snapshot.diagnosticTransport(null))
        assertEquals(NetworkTransport.Ethernet, snapshot.diagnosticTransport(NetworkTransport.Ethernet))
        assertEquals(NetworkTransport.Wifi, NetworkSnapshot().diagnosticTransport(null))
    }

    @Test
    fun `selected Ethernet only shows client data even if Wi-Fi is active`() {
        val wifiProperties = NetworkProperties(gateways = listOf("192.0.2.1"))
        val wifi = NetworkConnection(NetworkTransport.Wifi, "wlan0", InternetState.Validated, wifiProperties)
        val client = EthernetInterface("eth0", carrier = true)
        val tether = EthernetInterface("eth1", carrier = true)
        val snapshot = NetworkSnapshot(
            connections = listOf(wifi, NetworkConnection(NetworkTransport.Ethernet, "eth1", InternetState.Unvalidated)),
            activeRoute = ActiveNetworkRoute(2, NetworkTransport.Wifi, "wlan0"),
            defaultProperties = wifiProperties,
            ethernet = listOf(client, tether),
            tethering = TetheringState.Active(setOf("eth1")),
        )
        assertEquals(listOf(wifi), snapshot.connectionsForDisplay(NetworkTransport.Wifi))
        val wired = snapshot.connectionsForDisplay(NetworkTransport.Ethernet).single()
        assertEquals("eth0", wired.interfaceName)
        assertEquals(InternetState.Unknown, wired.internet)
        assertTrue(wired.properties.addressFields().isEmpty())
        assertTrue(snapshot.copy(ethernet = listOf(client.copy(carrier = false), tether))
            .connectionsForDisplay(NetworkTransport.Ethernet).isEmpty())
    }

    @Test
    fun `addresses retain prefixes and mask without internal scope names`() {
        val fields = NetworkProperties(
            addresses = listOf(InterfaceAddress("192.0.2.5", 24, true), InterfaceAddress("fe80::2%wlan0", 64, false)),
            gateways = listOf("fe80::1%wlan0"),
            dnsServers = listOf("fe80::3%wlan0"),
        ).addressFields().toMap()
        assertEquals("192.0.2.5/24", fields["IPv4"])
        assertEquals("fe80::2/64", fields["IPv6"])
        assertEquals("255.255.255.0", fields["Маска IPv4"])
        assertEquals("fe80::1", fields["Шлюз"])
        assertEquals("fe80::3", fields["DNS"])
    }

    @Test
    fun `wired details leave the mask in the main section and show only a known MTU`() {
        val properties = NetworkProperties(addresses = listOf(InterfaceAddress("192.0.2.5", 24, true)),
            gateways = listOf("192.0.2.1"), mtuBytes = 1500)
        val wired = NetworkConnection(NetworkTransport.Ethernet, "eth0", InternetState.Unknown, properties)
        assertEquals(listOf("Локальный IPv4" to "192.0.2.5/24", "Адрес роутера" to "192.0.2.1"),
            properties.localAddressFields(useRouterLabels = true))
        assertEquals("Маска IPv4" to "255.255.255.0", properties.ipv4MaskField())
        assertEquals(listOf("Максимальный размер пакета" to "1500 байт"), wired.detailFields())
        assertTrue(wired.copy(properties = properties.copy(mtuBytes = null)).detailFields().isEmpty())
    }
}
