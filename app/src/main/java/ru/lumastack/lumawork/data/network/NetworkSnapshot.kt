package ru.lumastack.lumawork.data.network

import java.util.Locale

internal enum class NetworkTransport { Cellular, Wifi, Ethernet, Vpn, Other }
internal enum class InternetState { Unknown, Disconnected, Unvalidated, CaptivePortal, Validated }

internal data class DeviceNetworkInfo(
    val manufacturer: String,
    val model: String,
    val androidVersion: String,
    val apiLevel: Int,
    val networkStatePermission: Boolean,
)

internal data class UsbEthernetAdapter(
    val name: String?,
    val vendorProduct: String,
    val chipset: String?,
    val interfaceNames: Set<String>,
)

internal data class InterfaceAddress(
    val address: String,
    val prefixLength: Int,
    val ipv4: Boolean,
    val linkLocal: Boolean = false,
)

internal data class NetworkProperties(
    val addresses: List<InterfaceAddress> = emptyList(),
    val gateways: List<String> = emptyList(),
    val dnsServers: List<String> = emptyList(),
    val dhcpServer: String? = null,
    val mtuBytes: Int? = null,
)

internal data class EthernetInterface(
    val name: String,
    val carrier: Boolean? = null,
    val speedMbps: Int? = null,
    val properties: NetworkProperties = NetworkProperties(),
    val receivedBytes: Long? = null,
    val sentBytes: Long? = null,
    val clientProperties: NetworkProperties? = null,
    val macAddress: String? = null,
    val observedSinceMillis: Long? = null,
)

internal data class NetworkConnection(
    val transport: NetworkTransport,
    val interfaceName: String?,
    val internet: InternetState,
    val properties: NetworkProperties = NetworkProperties(),
    val speedMbps: Int? = null,
    val macAddress: String? = null,
    val wifi: WifiConnectionDetails? = null,
    val route: ActiveNetworkRoute? = null,
    val canProbeInternet: Boolean = false,
    val observedSinceMillis: Long? = null,
)

internal data class MobileDataDetails(
    val operator: String?,
    val networkType: String?,
    val roaming: Boolean?,
    val signal: MobileSignal? = null,
)

internal data class MobileSignal(
    val expiresAtMillis: Long,
    val powerDbm: Int?,
    val qualityDb: Int?,
    val signalToNoiseDb: Int?,
)

internal data class ActiveNetworkRoute(
    val handle: Long,
    val transport: NetworkTransport,
    val interfaceName: String?,
)

internal sealed interface TetheringState {
    data object Unknown : TetheringState
    data object Inactive : TetheringState
    data class Active(val interfaces: Set<String>) : TetheringState
}

internal enum class EthernetStatus {
    Active, Inactive, AwaitingAdapter, CableDisconnected, NoInternet, Blocked, UnsupportedUsb, Unknown,
}

internal data class NetworkSnapshot(
    val device: DeviceNetworkInfo? = null,
    val usbHost: Boolean? = null,
    val usbAdapters: List<UsbEthernetAdapter>? = null,
    val ethernet: List<EthernetInterface> = emptyList(),
    val interfaces: List<String> = emptyList(),
    val internet: InternetState = InternetState.Unknown,
    val transport: NetworkTransport? = null,
    val defaultProperties: NetworkProperties = NetworkProperties(),
    val tethering: TetheringState = TetheringState.Unknown,
    val observedTetheringStart: Long? = null,
    val tetheringRestricted: Boolean = false,
    val activeRoute: ActiveNetworkRoute? = null,
    val connections: List<NetworkConnection> = emptyList(),
    val mobileData: MobileDataDetails? = null,
) {
    private val tetheredInterfaces: Set<String>
        get() = (tethering as? TetheringState.Active)?.interfaces.orEmpty()

    val ethernetClients: List<EthernetInterface>
        get() = ethernet.filter { link ->
            link.name !in tetheredInterfaces && link.carrier != false &&
                (link.clientProperties != null || link.carrier == true)
        }

    val awaitingEthernetClient: Boolean
        get() = tethering !is TetheringState.Active && usbAdapters?.isNotEmpty() == true && ethernetClients.isEmpty()

    private val relevantInterfaces: List<EthernetInterface>
        get() {
            val activeNames = (tethering as? TetheringState.Active)?.interfaces
            val adapterNames = usbAdapters.orEmpty().flatMap { it.interfaceNames }
            return when {
                activeNames != null -> ethernet.filter { it.name in activeNames }
                adapterNames.isNotEmpty() -> ethernet.filter { it.name in adapterNames }
                else -> ethernet
            }
        }

    val carrier: Boolean?
        get() {
            val links = relevantInterfaces
            return when {
                links.any { it.carrier == true } -> true
                links.isNotEmpty() && links.all { it.carrier == false } -> false
                else -> null
            }
        }

    val ethernetStatus: EthernetStatus
        get() = when {
            tethering is TetheringState.Active && carrier != false -> EthernetStatus.Active
            tetheringRestricted -> EthernetStatus.Blocked
            usbHost == false && usbAdapters.isNullOrEmpty() && ethernet.isEmpty() -> EthernetStatus.UnsupportedUsb
            carrier == false -> EthernetStatus.CableDisconnected
            usbHost == true && usbAdapters?.isEmpty() == true && ethernet.isEmpty() -> EthernetStatus.AwaitingAdapter
            internet == InternetState.Disconnected -> EthernetStatus.NoInternet
            tethering == TetheringState.Inactive -> EthernetStatus.Inactive
            else -> EthernetStatus.Unknown
        }
}

internal fun NetworkSnapshot.withConnectionTimes(previous: NetworkSnapshot, now: Long): NetworkSnapshot {
    val existingRoutes = previous.connections.associateBy { it.route }
    val previousWired = previous.ethernetClients.associateBy { it.name }
    val wiredClients = ethernetClients.map { it.name }.toSet()
    val disconnectedWired = ethernet.filter { it.carrier == false }.map { it.name }.toSet()
    return copy(
        connections = connections.map { link ->
            val route = link.route ?: return@map link
            if (link.transport == NetworkTransport.Ethernet && link.interfaceName in disconnectedWired) {
                return@map link.copy(observedSinceMillis = null)
            }
            val previousCarrierOnly = previousWired[link.interfaceName]?.observedSinceMillis?.takeIf {
                previous.connections.none { it.interfaceName == link.interfaceName && it.route != null }
            }
            link.copy(observedSinceMillis = existingRoutes[route]?.observedSinceMillis ?: previousCarrierOnly ?: now)
        },
        ethernet = ethernet.map { link ->
            link.copy(observedSinceMillis = if (link.name in wiredClients) {
                previousWired[link.name]?.observedSinceMillis ?: now
            } else null)
        },
    )
}

internal fun ethernetMacAddress(bytes: ByteArray?): String? {
    if (bytes?.size != 6 || (bytes[0].toInt() and 1) != 0) return null
    if (bytes.drop(1).all { it == 0.toByte() } && (bytes[0] == 0.toByte() || bytes[0] == 2.toByte())) return null
    return bytes.joinToString(":") { "%02X".format(Locale.ROOT, it.toInt() and 0xff) }
}

internal fun legacyTetheringState(
    active: Set<String>?,
    identifiedEthernet: Set<String>,
): TetheringState {
    if (active == null) return TetheringState.Unknown
    if (active.isEmpty()) return TetheringState.Inactive
    val ethernet = active.intersect(identifiedEthernet)
    return if (ethernet.isEmpty()) TetheringState.Unknown else TetheringState.Active(ethernet)
}

internal fun resolveTetheringState(official: Set<String>?, legacy: TetheringState): TetheringState =
    when {
        official == null -> legacy
        official.isEmpty() -> TetheringState.Inactive
        else -> TetheringState.Active(official)
    }

internal fun tetheringStartTime(
    previous: TetheringState,
    current: TetheringState,
    previousStart: Long?,
    now: Long,
): Long? = when {
    current !is TetheringState.Active -> null
    previous == current -> previousStart
    previous == TetheringState.Inactive -> now
    else -> null
}
