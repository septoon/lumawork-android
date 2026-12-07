package ru.lumastack.lumawork.data.network

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.TrafficStats
import android.net.wifi.SupplicantState
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import android.telephony.CellInfo
import android.telephony.CellSignalStrengthLte
import android.telephony.CellSignalStrengthNr
import android.telephony.SignalStrength
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.atomic.AtomicReference

internal class NetworkMonitor(private val context: Context, private val tethering: EthernetTethering) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
    private val telephony = context.getSystemService(TelephonyManager::class.java)
    private val usb = UsbEthernetDetector(context)

    fun observe(refreshes: Flow<Unit>): Flow<NetworkSnapshot> = callbackFlow {
        val wakeups = Channel<Unit>(Channel.CONFLATED)
        val official = AtomicReference<Set<String>?>(null)
        val legacy = AtomicReference<Set<String>?>(null)
        val observedNetworks = AtomicReference<Map<Network, ObservedNetwork>>(emptyMap())
        val device = DeviceNetworkInfo(
            manufacturer = Build.MANUFACTURER,
            model = Build.MODEL,
            androidVersion = Build.VERSION.RELEASE,
            apiLevel = Build.VERSION.SDK_INT,
            networkStatePermission = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_NETWORK_STATE) ==
                PackageManager.PERMISSION_GRANTED,
        )
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == EthernetTethering.TETHER_STATE_CHANGED) {
                    legacy.set(tethering.readLegacyInterfaces(intent))
                }
                wakeups.trySend(Unit)
            }
        }
        val systemEvents = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(EthernetTethering.TETHER_STATE_CHANGED)
            if (canReadWifiAccessPoints()) addAction(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION)
        }
        val receiverRegistered = runCatching {
            // These events are protected broadcasts. A networking module may run under a separate UID.
            val initial = ContextCompat.registerReceiver(context, receiver, systemEvents, ContextCompat.RECEIVER_EXPORTED)
            legacy.set(tethering.readLegacyInterfaces(initial))
        }.isSuccess

        val defaultCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { wakeups.trySend(Unit) }
            override fun onLost(network: Network) { wakeups.trySend(Unit) }
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { wakeups.trySend(Unit) }
            override fun onLinkPropertiesChanged(network: Network, links: LinkProperties) { wakeups.trySend(Unit) }
        }
        val networkEvents = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                observedNetworks.updateAndGet { networks ->
                    networks + (network to (networks[network] ?: ObservedNetwork()).copy(capabilities = caps))
                }
                wakeups.trySend(Unit)
            }

            override fun onLinkPropertiesChanged(network: Network, links: LinkProperties) {
                observedNetworks.updateAndGet { networks ->
                    networks + (network to (networks[network] ?: ObservedNetwork()).copy(links = links))
                }
                wakeups.trySend(Unit)
            }

            override fun onLost(network: Network) {
                observedNetworks.updateAndGet { networks -> networks - network }
                wakeups.trySend(Unit)
            }
        }
        val connectionCallback = if (Build.VERSION.SDK_INT >= 31 && canReadWifiAccessPoints()) {
            object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) =
                    networkEvents.onCapabilitiesChanged(network, caps)

                override fun onLinkPropertiesChanged(network: Network, links: LinkProperties) =
                    networkEvents.onLinkPropertiesChanged(network, links)

                override fun onLost(network: Network) = networkEvents.onLost(network)
            }
        } else networkEvents
        val defaultRegistered = device.networkStatePermission && connectivity != null && runCatching {
            connectivity.registerDefaultNetworkCallback(defaultCallback)
        }.isSuccess
        val connectionRegistered = device.networkStatePermission && connectivity != null && runCatching {
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            connectivity.registerNetworkCallback(request, connectionCallback)
        }.isSuccess
        val unregisterTethering = if (device.networkStatePermission) tethering.observe {
            official.set(it)
            wakeups.trySend(Unit)
        } else null

        launch {
            refreshes.collect { wakeups.trySend(Unit) }
        }
        launch(Dispatchers.IO) {
            var previous = NetworkSnapshot()
            var detailExpiry: Job? = null
            wakeups.trySend(Unit)
            for (ignored in wakeups) {
                detailExpiry?.cancel()
                val now = SystemClock.elapsedRealtime()
                val current = snapshot(device, official.get(), legacy.get(), observedNetworks.get())
                    .withConnectionTimes(previous, now)
                val start = tetheringStartTime(
                    previous.tethering, current.tethering, previous.observedTetheringStart, now,
                )
                previous = current.copy(observedTetheringStart = start)
                trySend(previous)
                detailExpiry = (current.connections.mapNotNull { it.wifi?.channelWidth?.expiresAtMillis } +
                    listOfNotNull(current.mobileData?.signal?.expiresAtMillis)).minOrNull()
                    ?.let { expiry -> launch {
                        delay((expiry - SystemClock.elapsedRealtime() + 1).coerceAtLeast(1))
                        wakeups.trySend(Unit)
                    } }
            }
        }
        awaitClose {
            wakeups.close()
            if (receiverRegistered) runCatching { context.unregisterReceiver(receiver) }
            if (defaultRegistered) runCatching { connectivity.unregisterNetworkCallback(defaultCallback) }
            if (connectionRegistered) runCatching { connectivity.unregisterNetworkCallback(connectionCallback) }
            unregisterTethering?.invoke()
        }
    }

    private fun snapshot(
        device: DeviceNetworkInfo,
        official: Set<String>?,
        legacy: Set<String>?,
        observed: Map<Network, ObservedNetwork>,
    ): NetworkSnapshot {
        val kernel = File("/sys/class/net")
        val systemInterfaces = runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().associateBy { it.name }
        }.getOrDefault(emptyMap())
        val kernelNames = runCatching { kernel.list().orEmpty().toSet() }.getOrDefault(emptySet()) + systemInterfaces.keys
        val adapters = usb.adapters(kernelNames.associateWith { File(kernel, it) })
        val adapterNames = adapters.orEmpty().flatMap { it.interfaceNames }.toSet()
        val wiredLinks = observed.values.filter { it.capabilities?.networkTransport() == NetworkTransport.Ethernet }
            .mapNotNull { entry -> entry.links?.let { links -> links.interfaceName?.let { it to links } } }.toMap()
        val wiredNames = wiredLinks.keys + adapterNames
        val currentTethering = resolveTetheringState(official, legacyTetheringState(legacy, wiredNames))
        val activeNames = (currentTethering as? TetheringState.Active)?.interfaces.orEmpty()

        val default = if (device.networkStatePermission) readDefaultNetwork() else DefaultNetwork()
        val ethernet = (wiredNames + activeNames).sorted().map { name ->
            readEthernetInterface(
                name, File(kernel, name), systemInterfaces[name], wiredLinks[name],
                usbMatched = name in adapterNames, isTethered = name in activeNames,
            )
        }
        val legacyWifi by lazy { legacyWifiInfo(default.route) }
        val scans by lazy {
            if (canReadWifiAccessPoints()) runCatching { wifi?.scanResults.orEmpty() }.getOrDefault(emptyList())
            else emptyList()
        }
        val connections = observed.mapNotNull { (network, entry) ->
            val (capabilities, links) = entry
            val caps = capabilities ?: return@mapNotNull null
            val transport = caps.networkTransport()
            val name = links?.interfaceName
            if (name in activeNames) return@mapNotNull null
            val wired = ethernet.firstOrNull { it.name == name }
            val wifiInfo = if (transport == NetworkTransport.Wifi) {
                val forNetwork = if (Build.VERSION.SDK_INT >= 29) caps.transportInfo as? WifiInfo else null
                forNetwork ?: legacyWifi.takeIf { default.route?.handle == network.networkHandle }
            } else null
            val speed = when {
                transport == NetworkTransport.Ethernet -> wired?.speedMbps
                else -> wifiInfo?.linkSpeed?.takeIf { it > 0 }
            }
            NetworkConnection(
                transport, name, caps.internetState(), links?.properties() ?: NetworkProperties(), speed,
                if (transport == NetworkTransport.Ethernet) wired?.macAddress
                else name?.let { readInterfaceMac(it, systemInterfaces[it]) },
                wifiInfo?.connectionDetails { scans },
                route = ActiveNetworkRoute(network.networkHandle, transport, name),
                canProbeInternet = caps.allowsInternetProbe(links, name),
            )
        }.distinct()
        return NetworkSnapshot(
            device = device,
            usbHost = runCatching { context.packageManager.hasSystemFeature(PackageManager.FEATURE_USB_HOST) }.getOrNull(),
            usbAdapters = adapters,
            ethernet = ethernet,
            interfaces = (kernelNames + wiredNames + activeNames + listOfNotNull(default.links?.interfaceName)).sorted(),
            internet = default.internet,
            transport = default.transport,
            defaultProperties = default.links?.properties() ?: NetworkProperties(),
            tethering = currentTethering,
            tetheringRestricted = tethering.isRestricted(),
            activeRoute = default.route,
            connections = connections,
            mobileData = readMobileData(),
        )
    }

    private fun readMobileData(): MobileDataDetails? {
        if (Build.VERSION.SDK_INT < 30) return null
        return runCatching {
            val id = SubscriptionManager.getActiveDataSubscriptionId()
            if (!SubscriptionManager.isValidSubscriptionId(id)) return null
            val activeSim = telephony?.createForSubscriptionId(id) ?: return null
            val operator = runCatching { operatorDisplayName(activeSim.networkOperatorName) }.getOrNull()
            val radioType = runCatching { activeSim.dataNetworkType }.getOrNull()
            val networkType = radioType?.let(::mobileNetworkType)
            val roaming = operator?.let { runCatching { activeSim.isNetworkRoaming }.getOrNull() }
            val signal = operator?.let { runCatching { activeSim.signalStrength?.mobileSignal(radioType) }.getOrNull() }
            if (SubscriptionManager.getActiveDataSubscriptionId() == id) {
                MobileDataDetails(operator, networkType, roaming, signal).takeIf { operator != null || networkType != null }
            } else null
        }.getOrNull()
    }

    private fun canReadWifiAccessPoints(): Boolean = wifi != null &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
        PackageManager.PERMISSION_GRANTED

    @Suppress("DEPRECATION")
    private fun legacyWifiInfo(route: ActiveNetworkRoute?): WifiInfo? {
        if (Build.VERSION.SDK_INT >= 31 || route?.transport != NetworkTransport.Wifi) return null
        return runCatching {
            wifi?.connectionInfo?.takeIf {
                it.supplicantState == SupplicantState.COMPLETED &&
                    connectivity?.activeNetwork?.networkHandle == route.handle
            }
        }.getOrNull()
    }

    private fun readEthernetInterface(
        name: String,
        kernel: File,
        systemInterface: NetworkInterface?,
        links: LinkProperties?,
        usbMatched: Boolean,
        isTethered: Boolean,
    ): EthernetInterface {
        val carrier = when (File(kernel, "carrier").readValue()) {
            "1" -> true
            "0" -> false
            else -> true.takeIf { usbMatched && links != null }
        }
        val speed = if (carrier != false && (carrier == true || links != null)) {
            File(kernel, "speed").readValue()?.toIntOrNull()?.takeIf { it > 0 }
        } else null
        val clientProperties = links?.properties()
        val properties = clientProperties ?: NetworkProperties()
        val macAddress = if (!isTethered && carrier != false && (links != null || carrier == true)) {
            readInterfaceMac(name, systemInterface)
        } else null
        val kernelAddresses = systemInterface?.interfaceAddresses.orEmpty().mapNotNull { address ->
            val ip = address.address ?: return@mapNotNull null
            val prefix = address.networkPrefixLength.toInt()
            ip.hostAddress?.let { InterfaceAddress(it, prefix, ip is Inet4Address, ip.isLinkLocalAddress) }
        }
        val received = if (Build.VERSION.SDK_INT >= 31) runCatching { TrafficStats.getRxBytes(name) }.getOrNull() else null
        val sent = if (Build.VERSION.SDK_INT >= 31) runCatching { TrafficStats.getTxBytes(name) }.getOrNull() else null
        return EthernetInterface(
            name, carrier, speed, properties.copy(addresses = (properties.addresses + kernelAddresses).distinct()),
            received?.takeIf { it >= 0 }, sent?.takeIf { it >= 0 },
            clientProperties = clientProperties, macAddress = macAddress,
        )
    }

    private data class ObservedNetwork(val capabilities: NetworkCapabilities? = null, val links: LinkProperties? = null)

    private data class DefaultNetwork(
        val internet: InternetState = InternetState.Unknown,
        val transport: NetworkTransport? = null,
        val links: LinkProperties? = null,
        val route: ActiveNetworkRoute? = null,
    )

    private fun readDefaultNetwork(): DefaultNetwork = runCatching {
        val manager = connectivity ?: return DefaultNetwork()
        val active = manager.activeNetwork ?: return DefaultNetwork(InternetState.Disconnected)
        val capabilities = manager.getNetworkCapabilities(active)
        val links = manager.getLinkProperties(active)
        val transport = capabilities?.networkTransport()
        DefaultNetwork(capabilities?.internetState() ?: InternetState.Unknown, transport, links,
            transport?.let { ActiveNetworkRoute(active.networkHandle, it, links?.interfaceName) })
    }.getOrDefault(DefaultNetwork())

    private fun readInterfaceMac(name: String, known: NetworkInterface?): String? = ethernetMacAddress(runCatching {
        (known ?: NetworkInterface.getByName(name))?.hardwareAddress
    }.getOrNull())

    private fun LinkProperties.properties() = NetworkProperties(
        addresses = linkAddresses.mapNotNull { address ->
            val ip = address.address
            ip.hostAddress?.let { InterfaceAddress(it, address.prefixLength, ip is Inet4Address, ip.isLinkLocalAddress) }
        },
        gateways = routes.filter { it.isDefaultRoute && it.`interface` == interfaceName }
            .mapNotNull { it.gateway?.takeUnless { address -> address.isAnyLocalAddress }?.hostAddress }.distinct(),
        dnsServers = dnsServers.mapNotNull { it.hostAddress }.distinct(),
        dhcpServer = if (Build.VERSION.SDK_INT >= 30) dhcpServerAddress?.hostAddress else null,
        mtuBytes = if (Build.VERSION.SDK_INT >= 29) mtu.takeIf { it > 0 } else null,
    )
}

internal fun operatorDisplayName(name: String?): String? = name?.trim()?.takeIf { it.any(Char::isLetter) }

@androidx.annotation.RequiresApi(30)
private fun SignalStrength.mobileSignal(radioType: Int?): MobileSignal? {
    val timestamp = timestampMillis
    val lifetimeMillis = 15_000L
    if (timestamp <= 0 || SystemClock.elapsedRealtime() - timestamp !in 0 until lifetimeMillis) return null
    val cell = when (radioType) {
        TelephonyManager.NETWORK_TYPE_LTE -> getCellSignalStrengths(CellSignalStrengthLte::class.java).singleOrNull()
        TelephonyManager.NETWORK_TYPE_NR -> getCellSignalStrengths(CellSignalStrengthNr::class.java).singleOrNull()
        else -> cellSignalStrengths.singleOrNull()
    } ?: return null
    val quality = when (cell) {
        is CellSignalStrengthLte -> cell.rsrq
        is CellSignalStrengthNr -> cell.ssRsrq
        else -> null
    }?.takeUnless { it == CellInfo.UNAVAILABLE }
    val signalToNoise = when (cell) {
        is CellSignalStrengthLte -> cell.rssnr.takeIf { it in -20..30 }
        is CellSignalStrengthNr -> cell.ssSinr.takeIf { it in -23..40 }
        else -> null
    }
    val power = cell.dbm.takeIf { it in -160..-1 }
    return if (power == null && quality == null && signalToNoise == null) null
        else MobileSignal(timestamp + lifetimeMillis, power, quality, signalToNoise)
}

@Suppress("DEPRECATION") // Older modems can still report these radio types.
private fun mobileNetworkType(type: Int): String? = when (type) {
    TelephonyManager.NETWORK_TYPE_GPRS, TelephonyManager.NETWORK_TYPE_EDGE,
    TelephonyManager.NETWORK_TYPE_CDMA, TelephonyManager.NETWORK_TYPE_1xRTT,
    TelephonyManager.NETWORK_TYPE_GSM -> "2G"
    TelephonyManager.NETWORK_TYPE_UMTS, TelephonyManager.NETWORK_TYPE_EVDO_0,
    TelephonyManager.NETWORK_TYPE_EVDO_A, TelephonyManager.NETWORK_TYPE_EVDO_B,
    TelephonyManager.NETWORK_TYPE_HSDPA, TelephonyManager.NETWORK_TYPE_HSUPA,
    TelephonyManager.NETWORK_TYPE_HSPA, TelephonyManager.NETWORK_TYPE_EHRPD,
    TelephonyManager.NETWORK_TYPE_HSPAP, TelephonyManager.NETWORK_TYPE_TD_SCDMA -> "3G"
    TelephonyManager.NETWORK_TYPE_LTE -> "4G (LTE)"
    TelephonyManager.NETWORK_TYPE_NR -> "5G"
    else -> null
}

internal fun NetworkCapabilities.networkTransport(): NetworkTransport = when {
    hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> NetworkTransport.Vpn
    hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> NetworkTransport.Ethernet
    hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> NetworkTransport.Wifi
    hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetworkTransport.Cellular
    else -> NetworkTransport.Other
}

private fun NetworkCapabilities.internetState(): InternetState = when {
    hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) -> InternetState.Validated
    hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) -> InternetState.CaptivePortal
    else -> InternetState.Unvalidated
}
