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
import android.net.wifi.WifiInfo
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.atomic.AtomicReference

internal class NetworkMonitor(private val context: Context, private val tethering: EthernetTethering) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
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
        val connectionCallback = object : ConnectivityManager.NetworkCallback() {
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
            wakeups.trySend(Unit)
            for (ignored in wakeups) {
                val current = snapshot(device, official.get(), legacy.get(), observedNetworks.get().values)
                val start = tetheringStartTime(
                    previous.tethering, current.tethering, previous.observedTetheringStart, SystemClock.elapsedRealtime(),
                )
                previous = current.copy(observedTetheringStart = start)
                trySend(previous)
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
        observed: Collection<ObservedNetwork>,
    ): NetworkSnapshot {
        val kernel = File("/sys/class/net")
        val systemInterfaces = runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().associateBy { it.name }
        }.getOrDefault(emptyMap())
        val kernelNames = runCatching { kernel.list().orEmpty().toSet() }.getOrDefault(emptySet()) + systemInterfaces.keys
        val adapters = usb.adapters(kernelNames.associateWith { File(kernel, it) })
        val adapterNames = adapters.orEmpty().flatMap { it.interfaceNames }.toSet()
        val wiredLinks = observed.filter { it.capabilities?.networkTransport() == NetworkTransport.Ethernet }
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
        val connections = observed.mapNotNull { (capabilities, links) ->
            val caps = capabilities ?: return@mapNotNull null
            val transport = caps.networkTransport()
            val name = links?.interfaceName
            if (name in activeNames) return@mapNotNull null
            val wired = ethernet.firstOrNull { it.name == name }
            val speed = when {
                transport == NetworkTransport.Ethernet -> wired?.speedMbps
                transport == NetworkTransport.Wifi && Build.VERSION.SDK_INT >= 29 ->
                    (caps.transportInfo as? WifiInfo)?.linkSpeed?.takeIf { it > 0 }
                else -> null
            }
            NetworkConnection(
                transport, name, caps.internetState(), links?.properties() ?: NetworkProperties(), speed,
                if (transport == NetworkTransport.Ethernet) wired?.macAddress
                else name?.let { readInterfaceMac(it, systemInterfaces[it]) },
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
        )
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
    )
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
