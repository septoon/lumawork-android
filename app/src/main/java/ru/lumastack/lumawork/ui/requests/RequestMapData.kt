package ru.lumastack.lumawork.ui.requests

import android.content.Context
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okio.ByteString.Companion.encodeUtf8
import ru.lumastack.lumawork.domain.requests.RequestDetailsData
import ru.lumastack.lumawork.domain.requests.closedAddress
import ru.lumastack.lumawork.domain.requests.closedRequestTypeTitle
import ru.lumastack.lumawork.domain.requests.normalizedClosedAddress
import ru.lumastack.lumawork.domain.simpleone.SimpleOneRequest
import java.time.LocalDateTime

internal const val WAREHOUSE_ID = "__warehouse__"

internal data class RequestPoint(val latitude: Double, val longitude: Double) {
    val valid get() = latitude in -85.05112878..85.05112878 && longitude in -180.0..180.0 &&
        (latitude != 0.0 || longitude != 0.0)

    companion object {
        fun parse(value: String?): RequestPoint? {
            val parts = value?.split(',')?.takeIf { it.size == 2 } ?: return null
            return RequestPoint(parts[0].toDoubleOrNull() ?: return null, parts[1].toDoubleOrNull() ?: return null)
                .takeIf { it.valid }
        }
    }
}

internal fun ownWarehouse(address: String?, user: String?, requests: List<SimpleOneRequest>): String? =
    address?.trim()?.takeIf {
        it.isNotEmpty() && !user.isNullOrBlank() && requests.isNotEmpty() && requests.all { row -> row.assignedUserId == user }
    }

internal data class MapRequest(
    val id: String, val address: String, val type: String, val key: String,
    val point: RequestPoint?, val urgent: Boolean = false, val deadline: LocalDateTime? = null,
)

internal data class RequestPin(val id: String, val point: RequestPoint, val icon: PinIcon)
internal data class PinIcon(val type: String, val urgent: Boolean, val overdue: Boolean)

private val urgentWords = setOf("критический", "критичный", "высокий", "срочно", "срочный", "urgent", "critical", "high")
private val wordSeparator = Regex("[^\\p{L}]+")
internal fun urgentPriority(value: String) = value.lowercase().split(wordSeparator).any { it in urgentWords }

private val spaces = Regex("\\s+")
internal fun addressKey(address: String, id: String): String {
    val normalized = normalizedClosedAddress(address, forMap = true).lowercase().trim().replace(spaces, " ")
    return (if (normalized.isBlank()) "request:$id" else "address:$normalized").encodeUtf8().sha256().hex()
}

/** Only confirmed positions, never a search result from another platform or a locality centroid. */
internal class RequestGeocoder(context: Context, private val owner: String) {
    private val saved = context.getSharedPreferences("request-pins-v1-" + owner.encodeUtf8().sha256().hex(), Context.MODE_PRIVATE)

    suspend fun resolve(requests: List<SimpleOneRequest>, warehouse: String?): List<MapRequest> {
        val keys = mutableMapOf<String, String>()
        fun key(address: String, id: String) = if (address.isBlank()) addressKey(address, id)
            else keys.getOrPut(address) { addressKey(address, id) }
        fun point(key: String) = RequestPoint.parse(saved.getString(key, null))
        val now = LocalDateTime.now()
        return buildList {
            for (request in requests) {
                currentCoroutineContext().ensureActive()
                val details = RequestDetailsData(request)
                val address = request.closedAddress().ifBlank { details.address }
                val key = key(address, request.id)
                add(MapRequest(request.id, address, closedRequestTypeTitle(details.type), key, point(key),
                    urgentPriority(request.priority), details.slaRemaining(now)?.let(now::plus)))
            }
            if (!warehouse.isNullOrBlank()) {
                val key = key(warehouse, WAREHOUSE_ID)
                add(MapRequest(WAREHOUSE_ID, warehouse, "Склад", key, point(key)))
            }
        }
    }

    fun save(item: MapRequest, point: RequestPoint?) {
        if (owner.isBlank() || point?.valid == false) return
        saved.edit().putString(item.key, point?.let { "${it.latitude},${it.longitude}" }).apply()
    }
}
