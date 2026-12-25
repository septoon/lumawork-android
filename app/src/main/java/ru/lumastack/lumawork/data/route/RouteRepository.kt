package ru.lumastack.lumawork.data.route

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ru.lumastack.lumawork.domain.model.AppSession
import ru.lumastack.lumawork.domain.route.excludesRoute
import ru.lumastack.lumawork.domain.route.exclusionKey
import ru.lumastack.lumawork.domain.route.restoringRoute
import ru.lumastack.lumawork.domain.route.RouteEndpointKind
import ru.lumastack.lumawork.domain.route.RouteWorkType
import ru.lumastack.lumawork.domain.route.RouteDayRecord
import ru.lumastack.lumawork.domain.route.RouteSettings
import ru.lumastack.lumawork.domain.route.defaultRouteDay
import ru.lumastack.lumawork.domain.route.normalizeRouteDay
import ru.lumastack.lumawork.domain.route.previousRouteFinishKind
import ru.lumastack.lumawork.domain.route.hasWorkData

class RouteRepository(
    private val api: RouteApi,
    private val cache: RouteCache,
) {
    private val profileChanges = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val gsmProfileChanges = profileChanges.asSharedFlow()
    fun gsmProfileSaved(owner: String) { profileChanges.tryEmit(owner) }
    private val cacheMutex = Mutex()
    private var archiveRevision = 0L
    suspend fun monthlyMileage(session: AppSession, monthKey: String): RouteMonthlyMileage? {
        val records = cache.readMonth(session.user.id, monthKey)
        val distanceByDate = records.mapNotNull { record ->
            record.distanceKm?.takeIf { it >= 0 }?.let { record.workType.storageKey(record.date) to it }
        }.toMap()
        if (distanceByDate.isEmpty()) return null
        return RouteMonthlyMileage(
            monthKey = monthKey,
            latestDate = distanceByDate.keys.map { it.take(10) }.maxOrNull() ?: "$monthKey-01",
            totalKm = distanceByDate.values.sum(),
        )
    }
    suspend fun readLocal(
        session: AppSession,
        date: String,
        settings: RouteSettings,
        workType: RouteWorkType = RouteWorkType.Pos,
    ): RouteDayRecord? = cache.read(session.user.id, date, workType)?.let {
        var record = normalizeRouteDay(it, date, settings)
        if (!record.sent && !record.queuedForSend && !record.hasManualEndpointSelection) {
            val inherited = newDay(session, date, settings, workType, refreshHistory = false)
            if (record.stops.first().address != inherited.stops.first().address) {
                record = record.copy(
                    stops = record.stops.mapIndexed { index, stop ->
                        if (index == 0) stop.copy(address = inherited.stops.first().address) else stop
                    },
                    distanceKm = null,
                    startEndpointKind = inherited.startEndpointKind,
                )
            }
        }
        record.copy(periodStartOdometer = if (cache.hasOdometerSetting(session.user.id, date.take(7))) cache.readOdometer(session.user.id, date.take(7)) else it.periodStartOdometer)
    }

    suspend fun readQueued(session: AppSession): List<RouteDayRecord> = cache.readQueued(session.user.id)
    suspend fun newDay(session: AppSession, date: String, settings: RouteSettings,
        workType: RouteWorkType, refreshHistory: Boolean): RouteDayRecord {
        val revision = cacheMutex.withLock { archiveRevision }
        val remote = if (refreshHistory) try { api.fetchHistory(session.token, date, settings).map { it.copy(sent = true) } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { emptyList() } else emptyList()
        return cacheMutex.withLock {
            val acceptedRemote = remote.takeIf { revision == archiveRevision }.orEmpty()
            val local = cache.readAll(session.user.id)
            val history = (acceptedRemote + local.filter { it.hasWorkData() || it.sent || it.distanceKm != null })
                .associateBy { it.workType.storageKey(it.date) }.values.toList()
            val excluded = cache.excludedDates(session.user.id)
            // Keep remote history available offline without replacing local edits.
            acceptedRemote.filter { candidate -> (candidate.date < date || candidate.date == date && candidate.workType != workType && candidate.sent) && !excluded.excludesRoute(candidate.date, candidate.workType) &&
                local.none { it.date == candidate.date && it.workType == candidate.workType &&
                    (it.hasWorkData() || it.sent || it.distanceKm != null || it.hasManualEndpointSelection) } }
                .forEach { cache.save(session.user.id, it) }
            val (start, finish) = cache.endpointDefaults(session.user.id)
            fun endpoint(value: String?) = RouteEndpointKind.entries.firstOrNull {
                it.wireValue == value && settings.address(it).isNotBlank()
            }
            val first = endpoint(start) ?: previousRouteFinishKind(
                history + acceptedRemote.filter { it.date == date && it.sent }, date, workType, settings, excluded
            )
            val day = defaultRouteDay(date, settings, workType, first)
            val last = endpoint(finish) ?: return@withLock day
            day.copy(stops = day.stops.dropLast(1) + day.stops.last().copy(address = settings.address(last)))
        }
    }
    suspend fun readMonth(session: AppSession, month: String): List<RouteDayRecord> = cache.readMonth(session.user.id, month)
    suspend fun refreshMonth(session: AppSession, month: String, settings: RouteSettings): List<RouteDayRecord> {
        val revision = cacheMutex.withLock { archiveRevision }
        val remote = api.fetchMonth(session.token, month, settings).map { it.copy(sent = true) }
        return cacheMutex.withLock {
            if (revision != archiveRevision) return@withLock cache.readMonth(session.user.id, month)
            val excluded = cache.excludedDates(session.user.id)
            remote.filterNot { excluded.excludesRoute(it.date, it.workType) }.forEach { candidate ->
                val local = cache.read(session.user.id, candidate.date, candidate.workType)
                if (local == null || local.sent) cache.save(session.user.id, candidate)
            }
            remote.filterNot { excluded.excludesRoute(it.date, it.workType) }
        }
    }
    suspend fun pendingRestores(session: AppSession): Set<String> = cache.pendingRestores(session.user.id)
    suspend fun excludedDates(session: AppSession): Set<String> = cache.excludedDates(session.user.id)
    suspend fun syncExcludedDates(session: AppSession): Set<String> {
        val revision = cacheMutex.withLock { archiveRevision }
        val dates = try { api.excludedDates(session.token) }
        catch (failure: RouteFailure.Http) { if (failure.status == 404) return cache.excludedDates(session.user.id) else throw failure }
        return cacheMutex.withLock {
            if (revision != archiveRevision) return@withLock cache.excludedDates(session.user.id)
            cache.saveExcludedDates(session.user.id, dates)
            dates
        }
    }
    suspend fun deleteDay(session: AppSession, date: String) {
        cacheMutex.withLock {
            api.deleteDay(session.token, date)
            cache.deleteDay(session.user.id, date)
            archiveRevision++
        }
    }

    suspend fun deleteRoute(session: AppSession, date: String, workType: RouteWorkType) {
        cacheMutex.withLock {
            api.deleteRoute(session.token, date, workType)
            cache.deleteRoute(session.user.id, date, workType)
            archiveRevision++
        }
    }

    suspend fun suggestedOdometer(session: AppSession, month: String): Int? = api.suggestedOdometer(session.token, month)
    suspend fun reportInputs(session: AppSession, month: String, preview: GsmMileagePreview): GsmReportInputs =
        api.reportInputs(session.token, month, preview)
    suspend fun saveGsmMileageDay(
        session: AppSession, month: String, change: GsmMileageDayChange, preview: GsmMileagePreview,
    ): GsmReportInputs = api.saveGsmMileageDay(session.token, month, change, preview)
    suspend fun sendGsmReport(
        session: AppSession, month: String, startOdometer: Int, endOdometer: Int?, useSuggestedStart: Boolean,
    ): GsmReportResult = api.sendGsmReport(session.token, month, startOdometer, endOdometer, useSuggestedStart)
    suspend fun officeAddresses(session: AppSession): List<String> = api.fetchOfficeAddresses(session.token)
    suspend fun hasOdometerSetting(session: AppSession, month: String): Boolean = cache.hasOdometerSetting(session.user.id, month)
    suspend fun readOdometer(session: AppSession, month: String): Int? = cache.readOdometer(session.user.id, month)
    suspend fun saveOdometer(session: AppSession, month: String, value: Int?) = cache.saveOdometer(session.user.id, month, value)

    suspend fun refresh(
        session: AppSession,
        date: String,
        settings: RouteSettings,
        local: RouteDayRecord?,
        workType: RouteWorkType = RouteWorkType.Pos,
    ): RouteDayRecord? {
        if (local != null && !local.sent && local.copy(periodStartOdometer = null) != defaultRouteDay(date, settings, workType)) return null
        // The caller accepts and caches this candidate only if the selected day has not been edited.
        return api.fetchDay(session.token, date, settings, workType)?.copy(sent = true)
    }

    suspend fun saveLocal(session: AppSession, record: RouteDayRecord) {
        cacheMutex.withLock { cache.save(session.user.id, record) }
    }

    suspend fun send(
        session: AppSession,
        record: RouteDayRecord,
    ): RouteDayRecord {
        cacheMutex.withLock {
            if (cache.excludedDates(session.user.id).excludesRoute(record.date, record.workType)) {
                cache.savePendingRestores(session.user.id, cache.pendingRestores(session.user.id) + record.workType.exclusionKey(record.date))
                archiveRevision++
            }
        }
        api.sendDay(session.token, record)
        cacheMutex.withLock {
            cache.savePendingRestores(session.user.id, cache.pendingRestores(session.user.id) - record.date - record.workType.exclusionKey(record.date))
            cache.saveExcludedDates(session.user.id, cache.excludedDates(session.user.id).restoringRoute(record.date, record.workType))
            archiveRevision++
        }
        return record.copy(sent = true, queuedForSend = false)
    }
}

data class RouteMonthlyMileage(val monthKey: String, val latestDate: String, val totalKm: Int)
