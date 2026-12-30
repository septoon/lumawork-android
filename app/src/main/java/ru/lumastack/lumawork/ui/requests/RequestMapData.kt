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
        fun api(fields: Map<String, String>): RequestPoint? {
            fun value(english: String, russian: String) = fields.entries.singleOrNull {
                val name = it.key.trim().lowercase()
                name == english || name == russian
            }?.value?.trim()?.replace(',', '.')?.toDoubleOrNull()
            return RequestPoint(value("latitude", "широта") ?: return null,
                value("longitude", "долгота") ?: return null).takeIf { it.valid }
        }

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
    val point: RequestPoint?, val urgent: Boolean = false, val deadline: LocalDateTime? = null, val manual: Boolean = false,
)

internal data class RequestPin(val id: String, val point: RequestPoint, val icon: PinIcon)
internal data class PinIcon(val type: String, val urgent: Boolean, val overdue: Boolean)

private val urgentWords = setOf("критический", "критичный", "высокий", "срочно", "срочный", "urgent", "critical", "high")
private val wordSeparator = Regex("[^\\p{L}]+")
internal fun urgentPriority(value: String) = value.lowercase().split(wordSeparator).any { it in urgentWords }

private val spaces = Regex("\\s+")
internal fun addressKey(address: String, id: String): String {
    val normalized = normalizedClosedAddress(address, forMap = true).lowercase().trim().replace(spaces, " ")
    return overrideKey(CrimeaAddress.parse(normalized), normalizedKey(normalized, id))
}

private fun overrideKey(address: CrimeaAddress?, legacy: String) =
    address?.let { ("house:" + it.identity).encodeUtf8().sha256().hex() } ?: legacy

private fun normalizedKey(normalized: String, id: String) = (if (normalized.isBlank()) "request:$id" else "address:$normalized").encodeUtf8().sha256().hex()

/** Persist only user overrides. Automatic matches follow the installed OSM version. */
internal class RequestGeocoder(private val context: Context, private val owner: String) {
    private val saved by lazy {
        context.getSharedPreferences("request-pins-v1-" + owner.encodeUtf8().sha256().hex(), Context.MODE_PRIVATE)
    }

    suspend fun resolve(requests: List<SimpleOneRequest>, warehouse: String?): List<MapRequest> =
        CrimeaAddressIndex(context).use { index ->
            val parsed = mutableMapOf<String, Pair<String, CrimeaAddress?>>()
            val matches = mutableMapOf<String, RequestPoint?>()
            val now = LocalDateTime.now()
            fun resolveOne(id: String, address: String, type: String, request: SimpleOneRequest? = null,
                           deadline: LocalDateTime? = null): MapRequest {
                val (text, parts) = parsed.getOrPut(address) {
                    val text = normalizedClosedAddress(address, forMap = true).lowercase().trim().replace(spaces, " ")
                    text to CrimeaAddress.parse(text)
                }
                val legacy = normalizedKey(text, id)
                val key = overrideKey(parts, legacy)
                val manual = RequestPoint.parse(saved.getString(key, null) ?: saved.getString(legacy, null))
                val point = manual ?: request?.let { RequestPoint.api(it.tableFields) } ?: run {
                    if (text !in matches) matches[text] = parts?.let(index::lookup)
                    matches[text]
                }
                return MapRequest(id, address, type, key, point, urgentPriority(request?.priority.orEmpty()), deadline, manual != null)
            }
            buildList {
                for (request in requests) {
                    currentCoroutineContext().ensureActive()
                    val details = RequestDetailsData(request)
                    add(resolveOne(request.id, request.closedAddress().ifBlank { details.address },
                        closedRequestTypeTitle(details.type), request, details.slaRemaining(now)?.let(now::plus)))
                }
                if (!warehouse.isNullOrBlank()) add(resolveOne(WAREHOUSE_ID, warehouse, "Склад"))
            }
        }

    fun save(item: MapRequest, point: RequestPoint?) {
        if (owner.isBlank() || point?.valid == false) return
        val text = normalizedClosedAddress(item.address, forMap = true).lowercase().trim().replace(spaces, " ")
        saved.edit().remove(normalizedKey(text, item.id)).putString(item.key, point?.let { "${it.latitude},${it.longitude}" }).apply()
    }
}
