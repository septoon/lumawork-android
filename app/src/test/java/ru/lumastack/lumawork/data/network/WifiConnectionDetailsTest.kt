package ru.lumastack.lumawork.data.network

import android.net.wifi.ScanResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WifiConnectionDetailsTest {
    private val now = 42_000_000L
    private val connected = "2c:11:22:33:44:55"

    @Test
    fun `channel width uses only the newest fresh observation of the connected AP and frequency`() {
        val observations = sequenceOf(
            WifiAccessPointObservation(connected, 5180, ScanResult.CHANNEL_WIDTH_40MHZ, now - 7_000_000),
            WifiAccessPointObservation(connected.uppercase(), 5180, ScanResult.CHANNEL_WIDTH_80MHZ, now - 3_000_000),
            WifiAccessPointObservation(connected, 5200, ScanResult.CHANNEL_WIDTH_160MHZ, now - 1_000),
            WifiAccessPointObservation("2c:aa:bb:cc:dd:ee", 5180, ScanResult.CHANNEL_WIDTH_160MHZ, now),
        )
        assertEquals(WifiChannelWidth("80 МГц", 54_000), matchingWifiChannelWidth(connected, 5180, observations, now))
    }

    @Test
    fun `channel width rejects redacted APs and stale or future observations`() {
        val observations = sequenceOf(
            WifiAccessPointObservation(connected, 5180, ScanResult.CHANNEL_WIDTH_80MHZ, now - 15_000_000),
            WifiAccessPointObservation(connected, 5180, ScanResult.CHANNEL_WIDTH_80MHZ, now + 1),
        )
        assertNull(matchingWifiChannelWidth(connected, 5180, observations, now))
        val redacted = "02:00:00:00:00:00"
        assertNull(matchingWifiChannelWidth(redacted, 5180,
            sequenceOf(WifiAccessPointObservation(redacted, 5180, ScanResult.CHANNEL_WIDTH_80MHZ, now)), now))
    }

    @Test
    fun `legacy channel conversion shows only aligned Wi-Fi frequencies`() {
        assertEquals(14, legacyWifiChannel(2484))
        assertEquals(36, legacyWifiChannel(5180))
        assertNull(legacyWifiChannel(2414))
    }
}
