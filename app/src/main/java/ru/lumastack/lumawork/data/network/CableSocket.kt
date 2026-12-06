package ru.lumastack.lumawork.data.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants as Sock
import android.system.StructPollfd
import android.system.StructTimeval
import androidx.core.content.ContextCompat
import android.content.pm.PackageManager
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal fun Context.canUseCable(): Boolean = cablePermissionAvailable(
    Build.VERSION.SDK_INT,
    ContextCompat.checkSelfPermission(this, "android.permission.ACCESS_LOCAL_NETWORK") == PackageManager.PERMISSION_GRANTED,
)

internal class CableSocket(private val context: Context, val endpoint: CableEndpoint) {
    private var index = 0
    private var listener: FileDescriptor? = null
    private var client: FileDescriptor? = null
    private var closed = false

    @Synchronized
    fun open(): Int {
        check(!closed && listener == null)
        if (!context.canUseCable()) throw IOException("Local network permission unavailable")
        index = Os.if_nametoindex(endpoint.iface)
        if (!pathIsPresent()) throw IOException("Ethernet unavailable")
        val fd = Os.socket(Sock.AF_INET, Sock.SOCK_STREAM or Sock.SOCK_CLOEXEC or Sock.SOCK_NONBLOCK, Sock.IPPROTO_TCP)
        try {
            // Linux SO_BINDTOIFINDEX is the integer form of SO_BINDTODEVICE. A kernel that
            // rejects it never reaches bind/listen. No wildcard or address-only fallback.
            Os.setsockoptInt(fd, Sock.SOL_SOCKET, SO_BINDTOIFINDEX, index)
            Os.bind(fd, endpoint.address, 0)
            val bound = Os.getsockname(fd) as InetSocketAddress
            if (bound.address != endpoint.address) throw IOException("Ethernet address mismatch")
            if (!pathIsPresent()) throw IOException("Ethernet changed")
            Os.listen(fd, 4)
            listener = fd
            return bound.port
        } catch (failure: Exception) {
            runCatching { Os.close(fd) }
            throw failure
        }
    }

    @Suppress("DEPRECATION")
    fun pathIsPresent(): Boolean = runCatching {
        if (index <= 0 || !context.canUseCable() || Os.if_nametoindex(endpoint.iface) != index) return false
        val nic = NetworkInterface.getByIndex(index) ?: return false
        if (nic.name != endpoint.iface || !nic.isUp || nic.isVirtual ||
            nic.interfaceAddresses.none { it.address == endpoint.address && it.networkPrefixLength.toInt() == endpoint.prefix }) return false
        when (File("/sys/class/net/${endpoint.iface}/carrier").readValue()) {
            "1" -> true
            "0" -> false
            else -> {
                val manager = context.getSystemService(ConnectivityManager::class.java) ?: return false
                manager.allNetworks.any { network ->
                    val caps = manager.getNetworkCapabilities(network) ?: return@any false
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) &&
                        !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                        manager.getLinkProperties(network)?.let { links ->
                            links.interfaceName == endpoint.iface && links.linkAddresses.any {
                                it.address == endpoint.address && it.prefixLength == endpoint.prefix
                            }
                        } == true
                }
            }
        }
    }.getOrDefault(false)

    suspend fun serve(session: CableSession, handler: (FileDescriptor, Inet4Address) -> Unit) {
        val fd = synchronized(this) { listener } ?: return
        val input = StructPollfd().apply { this.fd = fd; events = Sock.POLLIN.toShort() }
        while (session.alive() && pathIsPresent()) {
            currentCoroutineContext().ensureActive()
            if (Os.poll(arrayOf(input), 600) <= 0) continue
            val accepted = try {
                Os.accept(fd, null)
            } catch (error: ErrnoException) {
                if (error.errno == Sock.EAGAIN || error.errno == Sock.EINTR) continue
                throw error
            }
            try {
                val allowed = synchronized(this) {
                    if (closed) false else {
                        client = accepted
                        true
                    }
                }
                if (!allowed || !session.alive() || !pathIsPresent()) continue
                val peer = (Os.getpeername(accepted) as? InetSocketAddress)?.address as? Inet4Address ?: continue
                val local = (Os.getsockname(accepted) as? InetSocketAddress)?.address
                if (local != endpoint.address || !endpoint.permitsPeer(peer)) continue
                val timeout = StructTimeval.fromMillis(4_000)
                Os.setsockoptTimeval(accepted, Sock.SOL_SOCKET, Sock.SO_RCVTIMEO, timeout)
                Os.setsockoptTimeval(accepted, Sock.SOL_SOCKET, Sock.SO_SNDTIMEO, timeout)
                handler(accepted, peer)
            } catch (_: IOException) {
                // A cancelled browser request closes only that connection. A link loss stops the loop.
            } catch (_: ErrnoException) {
                // The client may disconnect while its socket is being prepared.
            } finally {
                synchronized(this) {
                    if (client == accepted) client = null
                    runCatching { Os.close(accepted) }
                }
            }
        }
    }

    @Synchronized
    fun close() {
        closed = true
        client?.let { runCatching { Os.shutdown(it, Sock.SHUT_RDWR) } }
        listener?.let {
            runCatching { Os.shutdown(it, Sock.SHUT_RDWR) }
            runCatching { Os.close(it) }
        }
        listener = null
    }

    private companion object {
        const val SO_BINDTOIFINDEX = 62 // Linux UAPI, asm-generic/socket.h (Android ABIs).
    }
}
