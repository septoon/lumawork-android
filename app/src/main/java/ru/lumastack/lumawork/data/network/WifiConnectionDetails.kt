package ru.lumastack.lumawork.data.network

import android.net.wifi.ScanResult
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock

internal enum class WifiSignal { Weak, Moderate, Strong }

internal data class WifiConnectionDetails(
    val name: String? = null,
    val accessPoint: String? = null,
    val standard: Int? = null,
    val frequencyMhz: Int? = null,
    val channel: Int? = null,
    val security: Int? = null,
    val signalDbm: Int? = null,
    val signal: WifiSignal? = null,
    val receiveMbps: Int? = null,
    val transmitMbps: Int? = null,
    val channelWidth: WifiChannelWidth? = null,
)

internal data class WifiChannelWidth(val label: String, val expiresAtMillis: Long)

internal data class WifiAccessPointObservation(
    val bssid: String,
    val frequencyMhz: Int,
    val channelWidth: Int,
    val seenAtMicros: Long,
)

private const val ScanMaxAgeMicros = 15_000_000L

internal fun matchingWifiChannelWidth(
    accessPoint: String?,
    frequencyMhz: Int?,
    observations: Sequence<WifiAccessPointObservation>,
    nowMicros: Long,
): WifiChannelWidth? {
    val address = validAccessPoint(accessPoint) ?: return null
    if (frequencyMhz == null) return null
    val matching = observations.filter {
        it.bssid.equals(address, ignoreCase = true) && it.frequencyMhz == frequencyMhz &&
            it.seenAtMicros > 0 && nowMicros - it.seenAtMicros in 0 until ScanMaxAgeMicros
    }.maxByOrNull { it.seenAtMicros } ?: return null
    val width = when (matching.channelWidth) {
        ScanResult.CHANNEL_WIDTH_20MHZ -> "20 МГц"
        ScanResult.CHANNEL_WIDTH_40MHZ -> "40 МГц"
        ScanResult.CHANNEL_WIDTH_80MHZ -> "80 МГц"
        ScanResult.CHANNEL_WIDTH_160MHZ -> "160 МГц"
        ScanResult.CHANNEL_WIDTH_80MHZ_PLUS_MHZ -> "80 + 80 МГц"
        ScanResult.CHANNEL_WIDTH_320MHZ -> "320 МГц"
        else -> return null
    }
    return WifiChannelWidth(width, (matching.seenAtMicros + ScanMaxAgeMicros) / 1_000)
}

@Suppress("DEPRECATION")
internal fun WifiInfo.connectionDetails(scanResults: () -> List<ScanResult>): WifiConnectionDetails {
    val frequency = frequency.takeIf { it > 0 }
    val accessPoint = validAccessPoint(bssid)
    val signalDbm = rssi.takeIf { it in -126..-1 }
    return WifiConnectionDetails(
        name = ssid?.trim()?.removeSurrounding("\"")?.takeUnless {
            it.isBlank() || it.equals(WifiManager.UNKNOWN_SSID, ignoreCase = true)
        },
        accessPoint = accessPoint,
        standard = if (Build.VERSION.SDK_INT >= 30) wifiStandard else null,
        frequencyMhz = frequency,
        channel = frequency?.let { mhz ->
            if (Build.VERSION.SDK_INT >= 31) {
                ScanResult.convertFrequencyMhzToChannelIfSupported(mhz).takeIf { it > 0 }
            } else legacyWifiChannel(mhz)
        },
        security = if (Build.VERSION.SDK_INT >= 31) currentSecurityType else null,
        signalDbm = signalDbm,
        signal = signalDbm?.let { WifiSignal.entries[WifiManager.calculateSignalLevel(it, WifiSignal.entries.size)] },
        receiveMbps = if (Build.VERSION.SDK_INT >= 29) rxLinkSpeedMbps.takeIf { it > 0 } else null,
        transmitMbps = if (Build.VERSION.SDK_INT >= 29) txLinkSpeedMbps.takeIf { it > 0 } else null,
        channelWidth = if (accessPoint != null && frequency != null) {
            matchingWifiChannelWidth(accessPoint, frequency, scanResults().asSequence().mapNotNull { scan ->
                val address = scan.BSSID ?: return@mapNotNull null
                WifiAccessPointObservation(address, scan.frequency, scan.channelWidth, scan.timestamp)
            }, SystemClock.elapsedRealtimeNanos() / 1_000)
        } else null,
    )
}

internal fun legacyWifiChannel(mhz: Int): Int? = when {
    mhz == 2484 -> 14
    mhz in 2412..2472 && (mhz - 2407) % 5 == 0 -> (mhz - 2407) / 5
    mhz in 4910..4980 && (mhz - 4000) % 5 == 0 -> (mhz - 4000) / 5
    mhz in 5160..5885 && (mhz - 5000) % 5 == 0 -> (mhz - 5000) / 5
    else -> null
}

private fun validAccessPoint(address: String?): String? = address?.takeIf {
    it != "02:00:00:00:00:00" && it != "00:00:00:00:00:00" && WifiMacPattern.matches(it)
}

private val WifiMacPattern = Regex("(?i)[0-9a-f]{2}(:[0-9a-f]{2}){5}")
