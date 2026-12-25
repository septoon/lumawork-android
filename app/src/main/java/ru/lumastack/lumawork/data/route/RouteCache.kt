package ru.lumastack.lumawork.data.route

import android.content.Context
import java.security.MessageDigest
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import ru.lumastack.lumawork.domain.route.excludesRoute
import ru.lumastack.lumawork.domain.route.exclusionKey
import ru.lumastack.lumawork.domain.route.RouteWorkType
import ru.lumastack.lumawork.domain.route.RouteDayRecord

interface RouteCache {
    fun endpointDefaults(userId: String): Pair<String?, String?> = null to null
    suspend fun read(userId: String, date: String, workType: RouteWorkType = RouteWorkType.Pos): RouteDayRecord?
    suspend fun readQueued(userId: String): List<RouteDayRecord> = emptyList()
    suspend fun readAll(userId: String): List<RouteDayRecord> = emptyList()
    suspend fun readMonth(userId: String, monthKey: String): List<RouteDayRecord> = emptyList()
    suspend fun hasOdometerSetting(userId: String, monthKey: String): Boolean = readOdometer(userId, monthKey) != null
    suspend fun readOdometer(userId: String, monthKey: String): Int? = readMonth(userId, monthKey).firstNotNullOfOrNull { it.periodStartOdometer }
    suspend fun saveOdometer(userId: String, monthKey: String, value: Int?) {}
    suspend fun pendingRestores(userId: String): Set<String> = emptySet()
    suspend fun savePendingRestores(userId: String, dates: Set<String>) {}
    suspend fun excludedDates(userId: String): Set<String> = emptySet()
    suspend fun saveExcludedDates(userId: String, dates: Set<String>) {}
    suspend fun deleteDay(userId: String, date: String) { throw UnsupportedOperationException("Удаление маршрута недоступно.") }
    suspend fun deleteRoute(userId: String, date: String, workType: RouteWorkType) { throw UnsupportedOperationException("Удаление маршрута недоступно.") }
    suspend fun save(userId: String, record: RouteDayRecord)
}

class SharedPreferencesRouteCache(
    context: Context,
    private val json: Json,
) : RouteCache {
    private val preferences = context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)
    private val defaults = context.getSharedPreferences("route_defaults", Context.MODE_PRIVATE)
    override fun endpointDefaults(userId: String) =
        defaults.getString("$userId.start", null) to defaults.getString("$userId.finish", null)

    override suspend fun read(userId: String, date: String, workType: RouteWorkType): RouteDayRecord? = withContext(Dispatchers.IO) {
        preferences.getString(key(userId, workType.storageKey(date)), null)?.let { raw ->
            runCatching { json.decodeFromString<RouteDayRecord>(raw) }.getOrNull()
        }
    }

    override suspend fun readQueued(userId: String): List<RouteDayRecord> = withContext(Dispatchers.IO) {
        readAll(userId).filter { it.queuedForSend }
    }

    override suspend fun readAll(userId: String): List<RouteDayRecord> = withContext(Dispatchers.IO) {
        val prefix = "day_${userId.sha256()}_"
        preferences.all.asSequence().filter { (key, _) -> key.startsWith(prefix) }
            .mapNotNull { (_, value) -> (value as? String)?.let { raw -> runCatching { json.decodeFromString<RouteDayRecord>(raw) }.getOrNull() } }
            .toList()
    }

    override suspend fun readMonth(userId: String, monthKey: String): List<RouteDayRecord> = withContext(Dispatchers.IO) {
        val userHash = userId.sha256()
        preferences.all.asSequence().filter { (key, _) -> key.startsWith("day_${userHash}_${monthKey}-") }
            .mapNotNull { (_, value) -> (value as? String)?.let { raw -> runCatching { json.decodeFromString<RouteDayRecord>(raw) }.getOrNull() } }
            .toList()
    }

    override suspend fun hasOdometerSetting(userId: String, monthKey: String): Boolean = withContext(Dispatchers.IO) {
        preferences.contains("odometer_${userId.sha256()}_$monthKey") || readMonth(userId, monthKey).any { it.periodStartOdometer != null }
    }

    override suspend fun readOdometer(userId: String, monthKey: String): Int? = withContext(Dispatchers.IO) {
        val name = "odometer_${userId.sha256()}_$monthKey"
        if (preferences.contains(name)) preferences.getInt(name, -1).takeIf { it >= 0 }
        else readMonth(userId, monthKey).firstNotNullOfOrNull { it.periodStartOdometer }
    }

    override suspend fun saveOdometer(userId: String, monthKey: String, value: Int?) = withContext(Dispatchers.IO) {
        preferences.edit { putInt("odometer_${userId.sha256()}_$monthKey", value ?: -1) }
    }

    override suspend fun pendingRestores(userId: String): Set<String> = withContext(Dispatchers.IO) {
        preferences.getStringSet("restores_${userId.sha256()}", emptySet())!!.toSet()
    }
    override suspend fun savePendingRestores(userId: String, dates: Set<String>) = withContext(Dispatchers.IO) {
        preferences.edit(commit = true) { putStringSet("restores_${userId.sha256()}", dates) }
    }

    override suspend fun excludedDates(userId: String): Set<String> = withContext(Dispatchers.IO) {
        preferences.getStringSet("excluded_${userId.sha256()}", emptySet())!!.toSet()
    }
    override suspend fun saveExcludedDates(userId: String, dates: Set<String>) = withContext(Dispatchers.IO) {
        preferences.edit(commit = true) { putStringSet("excluded_${userId.sha256()}", dates) }
        val pending = pendingRestores(userId)
        val prefix = "day_${userId.sha256()}_"
        val obsolete = preferences.all.filterKeys { it.startsWith(prefix) }.mapNotNull { (_, value) ->
            (value as? String)?.let { runCatching { json.decodeFromString<RouteDayRecord>(it) }.getOrNull() }
        }.filter { dates.excludesRoute(it.date, it.workType) && !pending.excludesRoute(it.date, it.workType) && (it.sent || it.queuedForSend) }
        obsolete.forEach { deleteRoute(userId, it.date, it.workType) }
    }

    override suspend fun deleteDay(userId: String, date: String) = withContext(Dispatchers.IO) {
        val excluded = excludedDates(userId) + date
        savePendingRestores(userId, pendingRestores(userId) - date)
        preferences.edit(commit = true) {
            putStringSet("excluded_${userId.sha256()}", excluded)
            RouteWorkType.entries.forEach { remove(key(userId, it.storageKey(date))) }
        }
        Unit
    }

    override suspend fun deleteRoute(userId: String, date: String, workType: RouteWorkType) = withContext(Dispatchers.IO) {
        val excluded = excludedDates(userId) + workType.exclusionKey(date)
        savePendingRestores(userId, pendingRestores(userId) - workType.exclusionKey(date))
        preferences.edit(commit = true) {
            putStringSet("excluded_${userId.sha256()}", excluded)
            remove(key(userId, workType.storageKey(date)))
        }
        Unit
    }

    override suspend fun save(userId: String, record: RouteDayRecord) = withContext(Dispatchers.IO) {
        preferences.edit {
            putString(key(userId, record.workType.storageKey(record.date)), json.encodeToString(record))
        }
    }

    private fun key(userId: String, date: String): String = "day_${userId.sha256()}_$date"

    private fun String.sha256(): String = MessageDigest.getInstance("SHA-256")
        .digest(toByteArray())
        .joinToString("") { "%02x".format(it) }

    companion object {
        private const val FILE_NAME = "route_cache"
    }
}
