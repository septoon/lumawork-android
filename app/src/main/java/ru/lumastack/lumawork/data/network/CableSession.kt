package ru.lumastack.lumawork.data.network

import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.security.MessageDigest
import java.security.SecureRandom
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal const val CABLE_FILE_LIMIT = 32L * 1024 * 1024
internal const val CABLE_SELECTION_LIMIT = 64L * 1024 * 1024
internal const val CABLE_MAX_FILES = 6
internal const val CABLE_CODE_LIFETIME = 90_000L
internal const val CABLE_SESSION_LIFETIME = 300_000L

internal enum class CableMode { Files, Diagnostics }
internal enum class CablePeerInternet { Untested, Reached, Unreachable }

internal data class CableFile(val id: String, val name: String, val file: File, val size: Long)
internal data class CableOffer(val id: String, val name: String, val size: Long, val approved: Boolean = false)
internal data class CableSessionState(
    val paired: Boolean = false,
    val offer: CableOffer? = null,
    val peerInternet: CablePeerInternet = CablePeerInternet.Untested,
    val received: Boolean = false,
)

internal fun cablePermissionAvailable(api: Int, localPermissionGranted: Boolean) = api < 37 || localPermissionGranted

internal data class CableEndpoint(val iface: String, val address: Inet4Address, val prefix: Int) {
    fun permitsPeer(peer: InetAddress): Boolean {
        if (prefix !in 16..30 || peer !is Inet4Address || peer == address || !peer.isLocalCableAddress()) return false
        val mask = -1 shl (32 - prefix)
        val network = address.ipNumber() and mask
        val host = peer.ipNumber()
        return (host and mask) == network && host != network && host != (network or mask.inv())
    }
}

internal fun NetworkSnapshot.cableEndpoint(): CableEndpoint? {
    val links = ethernet.filter { it.carrier == true }
    val link = links.singleOrNull() ?: return null
    val addresses = link.properties.addresses.filter { it.ipv4 }.mapNotNull { address ->
        val ip = parseCableIpv4(address.address) ?: return@mapNotNull null
        if (!ip.isLocalCableAddress() || address.prefixLength !in 16..30) return@mapNotNull null
        CableEndpoint(link.name, ip, address.prefixLength)
    }
    return addresses.distinct().singleOrNull()
}

internal fun parseCableIpv4(value: String): Inet4Address? {
    val parts = value.split('.')
    if (parts.size != 4) return null
    val bytes = parts.map { it.toIntOrNull()?.takeIf { number -> number in 0..255 }?.toByte() ?: return null }
    return InetAddress.getByAddress(bytes.toByteArray()) as? Inet4Address
}

private fun Inet4Address.ipNumber(): Int = address.fold(0) { result, byte -> (result shl 8) or (byte.toInt() and 255) }
private fun Inet4Address.isLocalCableAddress() = isSiteLocalAddress || isLinkLocalAddress

internal fun safeCableFileName(value: String): String = value
    .replace(Regex("[\\\\/\\p{Cc}\\p{Cf}]"), "_")
    .trim().take(130).takeUnless { it.isBlank() || it == "." || it == ".." } ?: "Файл"

internal class CableSession(
    val mode: CableMode,
    private val endpoint: CableEndpoint,
    files: List<CableFile>,
    private val now: () -> Long,
) {
    private val random = SecureRandom()
    private val files = if (mode == CableMode.Files) files.associateBy { it.id } else emptyMap()
    private val codeExpiry = now() + CABLE_CODE_LIFETIME
    val expiresAt = now() + CABLE_SESSION_LIFETIME
    private var code: String? = (100_000 + random.nextInt(900_000)).toString()
    private var token: String? = null
    private var peer: InetAddress? = null
    private var attempts = 0
    private var stopped = false
    private var uploadStarted = false
    private val mutableState = MutableStateFlow(CableSessionState())
    val state = mutableState.asStateFlow()

    @Synchronized
    fun pairingCode(): String? = code?.takeIf { alive() && now() < codeExpiry }

    @Synchronized
    fun alive(): Boolean = !stopped && now() < expiresAt &&
        (token != null || (attempts < 5 && now() < codeExpiry))

    @Synchronized
    fun pair(client: InetAddress, supplied: String): String? {
        val expected = pairingCode() ?: return null
        if (!endpoint.permitsPeer(client)) return null
        attempts++
        if (!constantTimeEqual(expected, supplied)) return null
        code = null
        peer = client
        return randomId().also {
            token = it
            mutableState.value = mutableState.value.copy(paired = true)
        }
    }

    @Synchronized
    fun authorized(client: InetAddress, supplied: String?): Boolean =
        alive() && peer == client && supplied != null && token?.let { constantTimeEqual(it, supplied) } == true

    @Synchronized fun outgoing(client: InetAddress, token: String?): List<CableFile> =
        if (authorized(client, token)) files.values.toList() else emptyList()

    @Synchronized fun download(client: InetAddress, token: String?, id: String): CableFile? =
        if (authorized(client, token)) files[id] else null

    @Synchronized
    fun offer(client: InetAddress, token: String?, name: String, size: Long): CableOffer? {
        val current = mutableState.value
        if (!authorized(client, token) || mode != CableMode.Files || current.offer != null || current.received ||
            size !in 0..CABLE_FILE_LIMIT) return null
        return CableOffer(randomId(), safeCableFileName(name), size).also {
            mutableState.value = current.copy(offer = it)
        }
    }

    @Synchronized
    fun decide(id: String, approve: Boolean): Boolean {
        val current = mutableState.value
        val offer = current.offer ?: return false
        if (!alive() || id != offer.id || uploadStarted || offer.approved) return false
        mutableState.value = current.copy(offer = if (approve) offer.copy(approved = true) else null)
        return true
    }

    @Synchronized
    fun beginUpload(client: InetAddress, token: String?, id: String, size: Long): CableOffer? {
        val offer = mutableState.value.offer ?: return null
        if (!authorized(client, token) || !offer.approved || offer.id != id || offer.size != size || uploadStarted) return null
        uploadStarted = true
        return offer
    }

    @Synchronized
    fun finishUpload(id: String, complete: Boolean): Boolean {
        val current = mutableState.value
        if (!uploadStarted || id != current.offer?.id) return false
        uploadStarted = false
        mutableState.value = current.copy(offer = null, received = complete && alive())
        return mutableState.value.received
    }

    @Synchronized
    fun reportInternet(client: InetAddress, token: String?, result: CablePeerInternet) {
        if (authorized(client, token) && mode == CableMode.Diagnostics) {
            mutableState.value = mutableState.value.copy(peerInternet = result)
        }
    }

    @Synchronized
    fun stop() {
        stopped = true
        code = null
        token = null
        peer = null
        uploadStarted = false
        mutableState.value = CableSessionState()
    }

    fun randomId(): String = ByteArray(20).also(random::nextBytes).joinToString("") { "%02x".format(it) }

    private fun constantTimeEqual(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
}
