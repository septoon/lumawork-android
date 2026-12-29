package ru.lumastack.lumawork.data.simpleone

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import ru.lumastack.lumawork.domain.simpleone.ClosedArchiveSource
import ru.lumastack.lumawork.domain.simpleone.ActiveRequestsStatusFilter
import ru.lumastack.lumawork.domain.simpleone.ClosedSimpleOneArchive
import ru.lumastack.lumawork.domain.simpleone.SimpleOneRequest
import ru.lumastack.lumawork.domain.simpleone.SimpleOneSnapshot
import ru.lumastack.lumawork.domain.simpleone.SimpleOneUser
import ru.lumastack.lumawork.domain.requests.normalizeHistoryTerminalId
import ru.lumastack.lumawork.domain.requests.terminalRequestHistory
import ru.lumastack.lumawork.domain.requests.closedRequestType
import ru.lumastack.lumawork.domain.requests.closedCompletionTime
import ru.lumastack.lumawork.domain.requests.closedRegistrationTime
import ru.lumastack.lumawork.domain.requests.closedClosureCode
import ru.lumastack.lumawork.domain.requests.isClosedReturnEquipment
import ru.lumastack.lumawork.domain.simpleone.SimpleOneRequestSource
import ru.lumastack.lumawork.domain.simpleone.ClosedRequestsSyncScope
import ru.lumastack.lumawork.domain.simpleone.ClosedRequestsSyncChange
import ru.lumastack.lumawork.domain.simpleone.ClosedRequestsSyncRecord
import ru.lumastack.lumawork.domain.simpleone.ClosedRequestsSyncCursor

class SimpleOneRepository(
    private val api: SimpleOneApi,
    private val sessionStore: SimpleOneSessionStore,
    private val cache: SimpleOneCache,
    private val supplementalCache: SimpleOneSupplementalCache = EmptySimpleOneSupplementalCache,
    val workStatistics: ru.lumastack.lumawork.data.analytics.WorkStatisticsSyncCoordinator? = null,
    private val isCurrentAppOwner: (String) -> Boolean = { true },
    private val nowEpochMillis: () -> Long = System::currentTimeMillis,
) {
    private val sessionMutex = Mutex()
    private val archiveMutex = Mutex()
    private val generations = mutableMapOf<String, Long>()
    private val detailMutex = Mutex()
    private val detailScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private data class DetailKey(val owner: String, val fingerprint: String, val request: SimpleOneRequest, val unknownVersionRequired: Boolean)
    private val detailTasks = mutableMapOf<DetailKey, Deferred<SimpleOneRequest>>()

    fun rememberedStatusFilter(ownerUserId: String): ActiveRequestsStatusFilter = sessionStore.readStatusFilter(ownerUserId)
    fun saveStatusFilter(ownerUserId: String, filter: ActiveRequestsStatusFilter) = sessionStore.saveStatusFilter(ownerUserId, filter)

    suspend fun storedSession(ownerUserId: String): StoredSimpleOneSession? = withContext(Dispatchers.IO) {
        if (isCurrentAppOwner(ownerUserId)) sessionStore.read(ownerUserId) else null
    }

    suspend fun rememberedUsername(ownerUserId: String): String = withContext(Dispatchers.IO) {
        sessionStore.readUsername(ownerUserId)
    }

    private suspend fun readSnapshot(session: StoredSimpleOneSession): SimpleOneSnapshot? {
        val fingerprint = simpleOneSessionFingerprint(session)
        val legacy = if (session.simpleOneUserId == null) {
            cache.read(session.ownerUserId)?.takeIf { it.sessionFingerprint == fingerprint }
        } else null
        val userId = session.simpleOneUserId ?: legacy?.currentUser?.sysId?.takeIf(String::isNotBlank) ?: return null
        return cache.read(simpleOneOwnerScope(session.ownerUserId, userId))
            ?.takeIf { it.currentUser?.sysId == userId }
            ?.copy(sessionFingerprint = fingerprint)
            ?: legacy
    }

    suspend fun readSnapshot(ownerUserId: String): SimpleOneSnapshot? {
        val session = storedSession(ownerUserId) ?: return null
        val snapshot = readSnapshot(session)
        return withCurrentSession(ownerUserId, session) { snapshot }
    }

    private suspend fun currentUser(session: StoredSimpleOneSession, cached: SimpleOneSnapshot? = null): SimpleOneUser {
        val fingerprint = simpleOneSessionFingerprint(session)
        val previous = cached?.takeIf { it.sessionFingerprint == fingerprint } ?: readSnapshot(session)
        val user = previous?.currentUser ?: api.currentUser(session.authKey)
        if (user.sysId.isBlank() || session.simpleOneUserId?.let { it != user.sysId } == true) {
            throw SimpleOneFailure.Unauthorized
        }
        if (previous?.currentUser == null || session.simpleOneUserId == null && confirmedUserId(session) == null) {
            withCurrentSession(session.ownerUserId, session) {
                val snapshot = SimpleOneSnapshot(currentUser = user, sessionFingerprint = fingerprint)
                cache.save(simpleOneOwnerScope(session.ownerUserId, user.sysId), snapshot)
                // Legacy credentials still use this fingerprinted entry to find the scoped cache.
                if (session.simpleOneUserId == null) cache.save(session.ownerUserId, snapshot)
            }
        }
        return user
    }

    /** Resolves identity for Coordination without fetching active or closed request lists. */
    suspend fun resolveCurrentUser(ownerUserId: String): SimpleOneSnapshot {
        val session = storedSession(ownerUserId) ?: throw SimpleOneFailure.MissingCredentials
        try {
            val user = currentUser(session)
            val previous = readSnapshot(session)
            return withCurrentSession(ownerUserId, session) {
                (previous ?: SimpleOneSnapshot()).copy(currentUser = user, sessionFingerprint = simpleOneSessionFingerprint(session))
            }
        } catch (error: SimpleOneFailure.Unauthorized) {
            sessionMutex.withLock { if (storedSession(ownerUserId) == session) withContext(Dispatchers.IO) { sessionStore.clear(ownerUserId) } }
            throw error
        }
    }

    private suspend fun confirmedUserId(session: StoredSimpleOneSession): String? =
        session.simpleOneUserId?.takeIf(String::isNotBlank)
            ?: readSnapshot(session)?.currentUser?.sysId?.takeIf(String::isNotBlank)

    private suspend fun readOwnedArchive(ownerUserId: String, userId: String): ClosedSimpleOneArchive? =
        supplementalCache.readClosedArchive(simpleOneOwnerScope(ownerUserId, userId))
            ?.takeIf { it.syncUserId == userId }

    suspend fun readClosedArchive(ownerUserId: String): ClosedSimpleOneArchive? {
        val session = storedSession(ownerUserId) ?: return null
        val userId = confirmedUserId(session) ?: return null
        val archive = readOwnedArchive(ownerUserId, userId)
        return withCurrentSession(ownerUserId, session) { archive }
    }

    suspend fun signIn(
        ownerUserId: String,
        username: String,
        password: String,
        cached: SimpleOneSnapshot?,
    ): SimpleOneSnapshot {
        authenticate(ownerUserId, username, password)
        return refresh(ownerUserId, cached)
    }

    /** Initial archive login never starts an active-list request. */
    suspend fun authenticate(ownerUserId: String, username: String, password: String) {
        val generation = sessionMutex.withLock {
            if (!isCurrentAppOwner(ownerUserId)) throw SimpleOneFailure.MissingCredentials
            ((generations[ownerUserId] ?: 0L) + 1).also { generations[ownerUserId] = it }
        }
        val authKey = api.login(username.trim(), password.trim())
        val user = api.currentUser(authKey)
        if (user.sysId.isBlank()) throw SimpleOneFailure.InvalidResponse
        val session = StoredSimpleOneSession(ownerUserId, authKey, username.trim(), user.sysId, java.util.UUID.randomUUID().toString())
        sessionMutex.withLock {
            currentCoroutineContext().ensureActive()
            if (generations[ownerUserId] != generation || !isCurrentAppOwner(ownerUserId)) {
                throw CancellationException("SimpleOne session changed")
            }
            val owner = simpleOneOwnerScope(ownerUserId, user.sysId)
            val active = cache.read(owner)?.takeIf { it.currentUser?.sysId == user.sysId } ?: SimpleOneSnapshot()
            cache.save(owner, active.copy(currentUser = user, sessionFingerprint = simpleOneSessionFingerprint(session)))
            withContext(Dispatchers.IO) { sessionStore.save(session) }
        }
    }

    private suspend fun <T> withCurrentSession(owner: String, session: StoredSimpleOneSession, block: suspend () -> T): T =
        sessionMutex.withLock {
            currentCoroutineContext().ensureActive()
            if (storedSession(owner) != session) throw CancellationException("SimpleOne session changed")
            block()
        }

    suspend fun refresh(
        ownerUserId: String,
        cached: SimpleOneSnapshot?,
        onSnapshot: suspend (SimpleOneSnapshot, Set<String>) -> Unit = { _, _ -> },
    ): SimpleOneSnapshot = withContext(Dispatchers.IO) {
        val session = storedSession(ownerUserId) ?: throw SimpleOneFailure.MissingCredentials
        try {
            val fingerprint = simpleOneSessionFingerprint(session)
            val currentUser = currentUser(session, cached)
            val owner = simpleOneOwnerScope(ownerUserId, currentUser.sysId)
            val listed = api.activeRequests(currentUser.sysId, session.authKey)
            var snapshot = SimpleOneSnapshot(currentUser, listed, nowEpochMillis(), fingerprint)
            // Persist and publish the useful list before any detail request can delay it.
            withCurrentSession(ownerUserId, session) { cache.save(owner, snapshot) }
            val pending = listed.mapTo(mutableSetOf()) { it.id }
            withCurrentSession(ownerUserId, session) { onSnapshot(snapshot, pending.toSet()) }
            coroutineScope {
                val queue = Channel<IndexedValue<SimpleOneRequest>>(Channel.UNLIMITED)
                listed.forEachIndexed { index, request -> queue.trySend(IndexedValue(index, request)) }
                queue.close()
                val completed = Channel<Pair<Int, SimpleOneRequest>>(4)
                val workers = List(minOf(4, listed.size)) {
                    launch {
                        for ((index, request) in queue) {
                            val detailed = try {
                                withCurrentSession(ownerUserId, session) { Unit }
                                requestDetails(ownerUserId, request, expectedSession = session)
                            }
                            catch (error: CancellationException) {
                                // A cancelled child launch does not fail coroutineScope by itself.
                                // Wake the collector rather than leaving an expected item missing.
                                completed.close(error)
                                throw error
                            }
                            catch (error: SimpleOneFailure.Unauthorized) { throw error }
                            catch (_: Exception) { request }
                            completed.send(index to detailed)
                        }
                    }
                }
                try {
                    val requests = listed.toMutableList()
                    repeat(listed.size) {
                        val (index, detailed) = completed.receive()
                        requests[index] = detailed
                        pending.remove(listed[index].id)
                        snapshot = snapshot.copy(activeRequests = requests.toList())
                        withCurrentSession(ownerUserId, session) { onSnapshot(snapshot, pending.toSet()) }
                    }
                    workers.forEach { it.join() }
                } finally { completed.cancel(); queue.cancel() }
            }
            withCurrentSession(ownerUserId, session) { cache.save(owner, snapshot) }
            snapshot
        } catch (error: SimpleOneFailure.Unauthorized) {
            sessionMutex.withLock {
                if (storedSession(ownerUserId) == session) withContext(Dispatchers.IO) { sessionStore.clear(ownerUserId) }
            }
            throw error
        }
    }

    suspend fun refreshClosedArchive(
        ownerUserId: String,
        cachedSnapshot: SimpleOneSnapshot? = null,
        scope: ClosedRequestsSyncScope = ClosedRequestsSyncScope.All,
        forceAuthoritativeBaseline: Boolean = false,
        allowRankingBaseline: Boolean = true,
        expectedSessionFingerprint: String? = null,
        onArchiveUpdated: suspend (ClosedSimpleOneArchive) -> Unit = {},
        onProgress: (String) -> Unit = {},
    ): ClosedSimpleOneArchive = archiveMutex.withLock {
        val session = storedSession(ownerUserId) ?: throw SimpleOneFailure.MissingCredentials
        var statisticsPass: ru.lumastack.lumawork.data.analytics.WorkStatisticsPass? = null
        try {
            val fingerprint = simpleOneSessionFingerprint(session)
            if (expectedSessionFingerprint != null && fingerprint != expectedSessionFingerprint) {
                throw CancellationException("SimpleOne session changed before ranking baseline")
            }
            val currentUser = currentUser(session, cachedSnapshot)
            val archiveOwner = simpleOneOwnerScope(ownerUserId, currentUser.sysId)
            val previous = readOwnedArchive(ownerUserId, currentUser.sysId)
            val hasScopeCursor = when (scope) {
                ClosedRequestsSyncScope.Monthly -> previous?.monthlyCursor != null || previous?.wideCursor != null
                ClosedRequestsSyncScope.All -> previous?.wideCursor != null
            }
            val hasCompletedBaseline = hasScopeCursor || previous?.lastWideSyncAtEpochMillis != null
            val canUseDelta = !forceAuthoritativeBaseline && previous?.isReady == true && hasCompletedBaseline
            // A complete, owned archive can seed the first publication after a successful delta.
            val canSeedFromArchive = canUseDelta && previous.lastWideSyncAtEpochMillis != null && !previous.hasPendingSync
            statisticsPass = workStatistics?.begin(ownerUserId, currentUser.sysId, fingerprint,
                allowBaseline = allowRankingBaseline || !canUseDelta || canSeedFromArchive)
            if (canUseDelta && (canSeedFromArchive || statisticsPass?.forceBaseline != true)) {
                // Older/imported archives can have rows and a monthly cursor without a wide baseline.
                // A completed full baseline remains valid when optional heads were unavailable or empty:
                // retain its null cursor and scan safely rather than repeatedly regenerating XLSX.
                val archive = updateClosedArchive(ownerUserId, session, currentUser.sysId,
                    requireNotNull(previous).copy(syncRevision = 1, syncUserId = currentUser.sysId),
                    scope, onProgress, onArchiveUpdated, statisticsPass)
                if (statisticsPass == null) workStatistics?.scheduleBaseline(ownerUserId, fingerprint) {
                    refreshClosedArchive(ownerUserId, cachedSnapshot, expectedSessionFingerprint = fingerprint)
                }
                return@withLock archive
            }
            // As on iOS, capture the server heads before the full XLSX baseline, never from the device clock.
            val heads = coroutineScope {
                ClosedRequestsSyncScope.entries.map { syncScope -> async {
                    try { api.closedSyncHead(currentUser.sysId, session.authKey, syncScope) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (unauthorized: SimpleOneFailure.Unauthorized) { throw unauthorized }
                    catch (_: Exception) { null }
                } }.awaitAll()
            }
            onProgress("Подготовка полного архива SimpleOne…")
            val (listed, source) = try {
                val xlsx = withTimeoutOrNull(150_000L) {
                    api.exportClosedRequests(currentUser.sysId, session.authKey)
                } ?: throw SimpleOneFailure.Http(408, "SimpleOne не подготовил XLSX-выгрузку.")
                onProgress("Обработка закрытых заявок…")
                val records = withContext(Dispatchers.Default) { SimpleOneXlsxParser.parse(xlsx) }
                records to ClosedArchiveSource.Xlsx
            } catch (error: CancellationException) { throw error }
            catch (error: SimpleOneFailure.Unauthorized) { throw error }
            catch (error: Exception) {
                val reason = when (error) {
                    is SimpleOneFailure.Http -> "http_${error.status}"
                    is SimpleOneFailure.Network -> "network"
                    is SimpleOneFailure.InvalidResponse -> "invalid_response"
                    is SimpleOneXlsxException -> "xlsx_parse"
                    else -> error.javaClass.simpleName
                }
                android.util.Log.w("SimpleOneSync", "xlsx baseline unavailable ($reason); using list API")
                onProgress("Загрузка всех страниц закрытых заявок…")
                api.closedRequests(currentUser.sysId, session.authKey) to ClosedArchiveSource.ListApi
            }
            onProgress("Проверяю поля архива: ${listed.size} заявок…")
            android.util.Log.i("SimpleOneSync", "baseline received=${listed.size} source=$source")
            val completed = completeClosedArchive(ownerUserId, session, currentUser.sysId, listed, source, onProgress)
            val records = withContext(Dispatchers.Default) {
                val existing = previous?.requests.orEmpty()
                val merged = existing.associateBy { it.number }.toMutableMap()
                completed.forEach { record ->
                    val old = merged[record.number]
                    val updated = if (old != null) record.mergeMissing(old) else record
                    var fields = old?.tableFields.orEmpty() + record.tableFields
                    val tin = closedMerchantTIN(record).ifBlank { old?.let(::closedMerchantTIN).orEmpty() }
                    if (tin.isNotBlank()) fields = fields + ("ИНН ТСП" to tin)
                    merged[record.number] = updated.copy(tableFields = fields)
                }
                merged.values.toList()
            }
            // Use the same owner-scoped, merged archive as the Analytics screen.
            val sourceIndex = statisticsPass?.let { pass -> withContext(Dispatchers.Default) {
                ru.lumastack.lumawork.data.analytics.WorkSourceIndex.baseline(ownerUserId, currentUser.sysId,
                    pass.identity.fingerprint, records, java.time.Instant.ofEpochMilli(nowEpochMillis()).toString())
                    .copy(monthlyCursor = heads[0], wideCursor = heads[1])
            } }
            val archive = ClosedSimpleOneArchive(records, nowEpochMillis(), true, source, 2,
                syncUpdatedAt = heads[1]?.updatedAt, syncUserId = currentUser.sysId,
                monthlyCursor = heads[0], wideCursor = heads[1], syncRevision = 1,
                lastWideSyncAtEpochMillis = nowEpochMillis())
            supplementalCache.saveClosedArchive(archiveOwner, archive) { commit -> withCurrentSession(ownerUserId, session, commit) }
            if (statisticsPass != null && sourceIndex != null) withCurrentSession(ownerUserId, session) {
                workStatistics!!.commit(statisticsPass, sourceIndex, true)
            }
            android.util.Log.i("SimpleOneSync", "baseline saved=${archive.requests.size} monthly=${archive.monthlyCursor != null} wide=${archive.wideCursor != null}")
            withCurrentSession(ownerUserId, session) { archive }
        } catch (error: SimpleOneFailure.Unauthorized) {
            sessionMutex.withLock {
                if (storedSession(ownerUserId) == session) withContext(Dispatchers.IO) { sessionStore.clear(ownerUserId) }
            }
            throw error
        } finally {
            statisticsPass?.let { workStatistics?.end(it) }
        }
    }.also { workStatistics?.resumePending() }

    private suspend fun updateClosedArchive(
        owner: String,
        session: StoredSimpleOneSession,
        userId: String,
        previous: ClosedSimpleOneArchive,
        scope: ClosedRequestsSyncScope,
        onProgress: (String) -> Unit,
        onArchiveUpdated: suspend (ClosedSimpleOneArchive) -> Unit,
        statisticsPass: ru.lumastack.lumawork.data.analytics.WorkStatisticsPass?,
    ): ClosedSimpleOneArchive {
        val archiveOwner = simpleOneOwnerScope(owner, userId)
        onProgress(if (scope == ClosedRequestsSyncScope.Monthly) "Проверяю текущий и прошлый месяцы…" else "Проверяю изменения архива…")
        val (knownVersions, recoveryCursor) = withContext(Dispatchers.Default) {
            val numbers = previous.requests.map { it.number }.toSet()
            val known = previous.syncRecords.filterValues { it.excluded || it.number in numbers }.mapValues { it.value.updatedAt }
            val missing = previous.syncRecords.filterValues { !it.excluded && it.number !in numbers }
                .map { (id, record) -> ClosedRequestsSyncCursor(record.updatedAt, id) }.minOrNull()
            known to missing
        }
        var checkpoint = previous
        val pending = linkedMapOf<String, ClosedRequestsSyncChange>()
        var checkpointAt: Long? = null
        val scopeCursor = if (scope == ClosedRequestsSyncScope.Monthly)
            previous.monthlyCursor ?: previous.wideCursor else previous.wideCursor
        val since = scopeCursor?.let { cursor -> recoveryCursor?.let { minOf(cursor, it) } ?: cursor }
        val batch = api.closedSyncChanges(userId, session.authKey, scope,
            since,
            knownVersions) { progress ->
            progress.changes.forEach { change ->
                if (pending[change.sysId]?.cursor?.let { it >= change.cursor } != true) pending[change.sysId] = change
            }
            if (pending.isNotEmpty() && (checkpointAt?.let { nowEpochMillis() - it >= 3_000 } != false)) {
                val updated = mergeClosedChanges(checkpoint, pending.values.toList()).copy(
                    updatedAtEpochMillis = nowEpochMillis(), hasPendingSync = true)
                // A checkpoint never advances the cursor or publishes a partial statistics index.
                supplementalCache.saveClosedArchive(archiveOwner, updated) { commit -> withCurrentSession(owner, session, commit) }
                withCurrentSession(owner, session) { onArchiveUpdated(updated) }
                checkpoint = updated
                pending.clear()
                checkpointAt = nowEpochMillis()
            }
            val total = progress.totalCount?.let { " из $it" }.orEmpty()
            onProgress("Проверено заявок: ${progress.scannedCount}$total")
        }
        val archive = mergeClosedChanges(checkpoint, batch.changes).copy(
            updatedAtEpochMillis = nowEpochMillis(), syncUserId = userId, hasPendingSync = false,
            monthlyCursor = if (scope == ClosedRequestsSyncScope.Monthly) batch.cursor ?: previous.monthlyCursor else previous.monthlyCursor,
            wideCursor = if (scope == ClosedRequestsSyncScope.All) batch.cursor ?: previous.wideCursor else previous.wideCursor,
            syncUpdatedAt = if (scope == ClosedRequestsSyncScope.All) batch.cursor?.updatedAt ?: previous.syncUpdatedAt else previous.syncUpdatedAt,
            lastWideSyncAtEpochMillis = if (scope == ClosedRequestsSyncScope.All) nowEpochMillis() else previous.lastWideSyncAtEpochMillis)

        val sourceIndex = statisticsPass?.let { pass -> withContext(Dispatchers.Default) {
            val timestamp = java.time.Instant.ofEpochMilli(nowEpochMillis()).toString()
            val previousIndex = pass.previous?.takeUnless { pass.forceBaseline }
            // A null delta is historical metadata. Only apply replacements actually merged into Analytics.
            val updated = previousIndex?.let { index ->
                val byNumber = if (batch.changes.isEmpty()) emptyMap() else archive.requests.associateBy { it.number }
                index.apply(batch.changes.filter { it.request != null }.map { it.copy(request = byNumber.getValue(it.number)) })
            }
            val index = updated?.takeIf { it.entries.size == archive.requests.size }
                ?: ru.lumastack.lumawork.data.analytics.WorkSourceIndex.baseline(owner, userId,
                    pass.identity.fingerprint, archive.requests, timestamp)
            index.copy(sourceSyncedAt = timestamp, monthlyCursor = archive.monthlyCursor, wideCursor = archive.wideCursor)
        } }
        supplementalCache.saveClosedArchive(archiveOwner, archive) { commit -> withCurrentSession(owner, session, commit) }
        if (statisticsPass != null && sourceIndex != null) withCurrentSession(owner, session) {
            workStatistics!!.commit(statisticsPass, sourceIndex, scope == ClosedRequestsSyncScope.All ||
                archive.lastWideSyncAtEpochMillis != null && !previous.hasPendingSync)
        }
        android.util.Log.i("SimpleOneSync", "sync scope=$scope changes=${batch.changes.size} saved=${archive.requests.size}")
        return withCurrentSession(owner, session) { archive }
    }

    private suspend fun mergeClosedChanges(archive: ClosedSimpleOneArchive, changes: List<ClosedRequestsSyncChange>): ClosedSimpleOneArchive =
        withContext(Dispatchers.Default) {
            if (changes.isEmpty()) return@withContext archive
            val known = archive.requests.associateBy { it.number }
            val merged = known.toMutableMap()
            val metadata = archive.syncRecords.toMutableMap()
            val idsByNumber = metadata.entries.associate { it.value.number to it.key }.toMutableMap()
            for (change in changes) {
                if (metadata[change.sysId]?.number?.let { it != change.number } == true ||
                    idsByNumber[change.number]?.let { it != change.sysId } == true ||
                    known[change.number]?.sysId?.takeIf(String::isNotBlank)?.let { it != change.sysId } == true) {
                    throw SimpleOneFailure.Http(409, "SimpleOne вернул конфликт идентификаторов для заявки ${change.number}. Архив не обновлён.")
                }
                change.request?.let { record ->
                    val oldFields = known[record.number]?.tableFields.orEmpty()
                    var fields = oldFields + record.tableFields
                    val tin = closedMerchantTIN(record).ifBlank { known[record.number]?.let(::closedMerchantTIN).orEmpty() }
                    if (tin.isNotBlank()) fields = fields + ("ИНН ТСП" to tin)
                    merged[record.number] = record.copy(tableFields = fields)
                }
                metadata[change.sysId] = ClosedRequestsSyncRecord(change.number, change.cursor.updatedAt, change.request == null)
                idsByNumber[change.number] = change.sysId
            }
            archive.copy(requests = if (merged == known) archive.requests else merged.values.toList(), syncRecords = metadata)
        }

    private fun SimpleOneRequest.needsClosedDetails(): Boolean =
        (workStatistics != null && rankingDates?.complete != true) || closedRequestType().isBlank() ||
        (if (isClosedReturnEquipment(closedRequestType())) closedRegistrationTime().isBlank()
        else closedCompletionTime().isBlank() || closedClosureCode().isBlank())

    private suspend fun completeClosedArchive(
        owner: String,
        session: StoredSimpleOneSession,
        userId: String,
        listed: List<SimpleOneRequest>,
        source: ClosedArchiveSource,
        onProgress: (String) -> Unit,
    ): List<SimpleOneRequest> {
        // Exports from older server presets may omit sys_id; resolve only their canonical REQ numbers.
        val identities = if (listed.any { it.needsClosedDetails() && it.sysId.isBlank() }) {
            onProgress("Поиск карточек неполных заявок…")
            api.closedRequests(userId, session.authKey).groupBy { it.number }
        } else emptyMap()
        val records = listed.map { record ->
            if (record.needsClosedDetails() && record.sysId.isBlank()) {
                val identity = identities[record.number]?.singleOrNull()?.takeIf { it.sysId.isNotBlank() }
                    ?: throw SimpleOneFailure.Http(409, "Не удалось найти карточку ${record.number}. Повторите обновление архива.")
                record.mergeMissing(identity).copy(source = SimpleOneRequestSource.Closed)
            } else record.copy(source = SimpleOneRequestSource.Closed)
        }
        val incomplete = records.filter { it.needsClosedDetails() ||
            (source == ClosedArchiveSource.ListApi && it.needsClosedText()) }
        if (incomplete.isEmpty()) return records
        val completed = mutableMapOf<String, SimpleOneRequest>()
        onProgress("Восстанавливаю архив: 0 из ${incomplete.size}")
        for (batch in incomplete.chunked(4)) {
            currentCoroutineContext().ensureActive()
            if (storedSession(owner) != session) throw CancellationException("SimpleOne session changed")
            val details = coroutineScope {
                batch.map { record -> async {
                    val detailed = when {
                        !record.needsClosedDetails() -> api.completeClosedText(record, session.authKey)
                        workStatistics != null -> api.statisticsDetails(record, session.authKey)
                        else -> api.requestDetails(record, session.authKey)
                    }.mergeMissing(record)
                    if (detailed.id != record.id || detailed.number != record.number) throw SimpleOneFailure.InvalidResponse
                    if (source == ClosedArchiveSource.ListApi && detailed.hasClosedPreview()) {
                        throw SimpleOneFailure.Http(422, "SimpleOne вернул обрезанный текст заявки. Архив не изменён.")
                    }
                    if (detailed.closedRequestType().isBlank() ||
                        detailed.closedCompletionTime().isBlank() && detailed.closedRegistrationTime().isBlank()) {
                        throw SimpleOneFailure.Http(422, "SimpleOne не вернул тип или дату заявки ${record.number}. Архив не обновлён; сохранённые данные остаются на устройстве.")
                    }
                    if (workStatistics != null && detailed.rankingDates?.complete != true) {
                        throw SimpleOneFailure.Http(422, "SimpleOne не вернул обязательные поля статистики. Повторите обновление архива.")
                    }
                    detailed.copy(source = SimpleOneRequestSource.Closed)
                } }.awaitAll()
            }
            details.forEach { completed[it.id] = it }
            onProgress("Восстанавливаю архив: ${completed.size} из ${incomplete.size}")
        }
        return records.map { completed[it.id] ?: it }
    }

    private suspend fun requireArchiveUser(session: StoredSimpleOneSession): String =
        confirmedUserId(session) ?: throw SimpleOneFailure.MissingCredentials

    suspend fun importClosedArchive(ownerUserId: String, bytes: ByteArray): ClosedSimpleOneArchive {
        val session = storedSession(ownerUserId) ?: throw SimpleOneFailure.MissingCredentials
        val userId = requireArchiveUser(session)
        return archiveMutex.withLock {
            val imported = withContext(Dispatchers.Default) { SimpleOneXlsxParser.parse(bytes) }
            val existing = readOwnedArchive(ownerUserId, userId)?.requests.orEmpty()
            val records = (existing + imported).associateBy { it.number.ifBlank { it.id } }.values.toList()
            val archive = ClosedSimpleOneArchive(records, nowEpochMillis(), true, ClosedArchiveSource.Xlsx, 2, syncUserId = userId)
            supplementalCache.saveClosedArchive(simpleOneOwnerScope(ownerUserId, userId), archive) { commit ->
                withCurrentSession(ownerUserId, session, commit)
            }
            withCurrentSession(ownerUserId, session) { archive }
        }
    }

    suspend fun exportClosedArchive(ownerUserId: String): ByteArray =
        exportClosedArchive(ownerUserId) { it }

    suspend fun <T> exportClosedArchive(ownerUserId: String, write: suspend (ByteArray) -> T): T {
        val session = storedSession(ownerUserId) ?: throw SimpleOneFailure.MissingCredentials
        val userId = requireArchiveUser(session)
        val records = readOwnedArchive(ownerUserId, userId)?.requests.orEmpty()
        val bytes = withContext(Dispatchers.Default) { ClosedRequestsXlsxExport.create(records) }
        return withCurrentSession(ownerUserId, session) { write(bytes) }
    }

    /** Device-local cleanup. This never calls the SimpleOne API. */
    suspend fun cleanupClosedArchive(ownerUserId: String, shouldRemove: (SimpleOneRequest) -> Boolean): ClosedSimpleOneArchive {
        val session = storedSession(ownerUserId) ?: throw SimpleOneFailure.MissingCredentials
        val userId = requireArchiveUser(session)
        return archiveMutex.withLock {
            val archive = readOwnedArchive(ownerUserId, userId)
                ?: ClosedSimpleOneArchive(isComplete = true, queryRevision = 2, syncUserId = userId)
            val updated = withContext(Dispatchers.Default) { archive.copy(requests = archive.requests.filterNot(shouldRemove)) }
            supplementalCache.saveClosedArchive(simpleOneOwnerScope(ownerUserId, userId), updated) { commit ->
                withCurrentSession(ownerUserId, session, commit)
            }
            withCurrentSession(ownerUserId, session) { updated }
        }
    }

    suspend fun warehouseRequests(ownerUserId: String, terminalId: String): List<SimpleOneRequest> {
        val session = storedSession(ownerUserId) ?: throw SimpleOneFailure.MissingCredentials
        fun normalize(raw: String) = raw.filter(Char::isLetterOrDigit).uppercase()
        val primaryId = terminalId.substringBefore(',').trim()
        val target = normalize(primaryId)
        return api.warehouseRequests(primaryId, session.authKey).filter { request ->
            val info = ru.lumastack.lumawork.domain.requests.requestInformation(request)
            val terminal = request.terminalId.ifBlank { info["id терминал"] ?: info["id терминала"].orEmpty() }
            val text = listOf(request.requestType, request.shortDescription, request.assignmentGroup, request.description,
                request.additionalInformation, request.clientService, request.clientServiceParent, request.tableFields.toString()).joinToString(" ").lowercase()
            val isWarehouse = text.contains("returnequip") || text.contains("return_equip") || text.contains("возврат") ||
                listOf("город склада", "складская заявка", "складские заявки", "номер принятого оборудования").any(text::contains)
            isWarehouse && target == normalize(terminal.substringBefore(','))
        }.distinctBy { it.id }.sortedByDescending { it.registeredAt }
    }

    suspend fun cachedTerminalHistory(ownerUserId: String, terminalId: String): List<SimpleOneRequest>? {
        val terminal = normalizeHistoryTerminalId(terminalId).takeIf(String::isNotEmpty) ?: return null
        val session = storedSession(ownerUserId) ?: return null
        val records = supplementalCache.readClosedArchive(historyCacheScope(session, terminal))?.requests
            ?.let { terminalRequestHistory(it, terminal) }
        return withCurrentSession(ownerUserId, session) { records }
    }

    suspend fun terminalHistory(ownerUserId: String, terminalId: String): List<SimpleOneRequest> {
        val terminal = normalizeHistoryTerminalId(terminalId)
        require(terminal.isNotEmpty()) { "Некорректный ID терминала." }
        val session = storedSession(ownerUserId) ?: throw SimpleOneFailure.MissingCredentials
        try {
            val records = terminalRequestHistory(api.terminalHistory(terminal, session.authKey), terminal)
            supplementalCache.saveClosedArchive(historyCacheScope(session, terminal), ClosedSimpleOneArchive(
                requests = records, updatedAtEpochMillis = nowEpochMillis(), isComplete = true, queryRevision = 2,
            )) { commit -> withCurrentSession(ownerUserId, session, commit) }
            return withCurrentSession(ownerUserId, session) { records }
        } catch (error: SimpleOneFailure.Unauthorized) {
            sessionMutex.withLock { if (storedSession(ownerUserId) == session) withContext(Dispatchers.IO) { sessionStore.clear(ownerUserId) } }
            throw error
        }
    }

    private suspend fun detailCacheScope(session: StoredSimpleOneSession): String =
        confirmedUserId(session)?.let { simpleOneOwnerScope(session.ownerUserId, it) }
            ?: "simpleone-session:${simpleOneSessionFingerprint(session)}"

    private suspend fun historyCacheScope(session: StoredSimpleOneSession, terminalId: String): String =
        "${detailCacheScope(session)}|terminal-history-v3|$terminalId"

    /** Optional card enrichment from local storage only; navigation must never start HTTP. */
    suspend fun cachedRequestDetails(ownerUserId: String, request: SimpleOneRequest): SimpleOneRequest? {
        val session = storedSession(ownerUserId) ?: return null
        val fingerprint = simpleOneSessionFingerprint(session)
        val entry = supplementalCache.readDetail(detailCacheScope(session), request.id)
            ?.takeIf { it.matches(request, fingerprint, false) } ?: return null
        return withCurrentSession(ownerUserId, session) { entry.request.mergeMissing(request).copy(source = request.source) }
    }

    private fun SimpleOneDetailCacheEntry.matches(request: SimpleOneRequest, fingerprint: String, requiresCurrentVersion: Boolean): Boolean =
        sessionFingerprint == fingerprint &&
            (if (requiresCurrentVersion) request.sysUpdatedAt.isNotBlank() && request.sysUpdatedAt == this.request.sysUpdatedAt
            else request.sysUpdatedAt.isBlank() || request.sysUpdatedAt == this.request.sysUpdatedAt) &&
            this.request.state == request.state && this.request.stateRaw == request.stateRaw &&
            (request.multicardState.isBlank() || this.request.multicardState == request.multicardState) &&
            this.request.deadline == request.deadline

    suspend fun requestDetails(
        ownerUserId: String, request: SimpleOneRequest, force: Boolean = false,
        requiresCurrentVersion: Boolean = false, expectedSession: StoredSimpleOneSession? = null,
    ): SimpleOneRequest {
        val session = storedSession(ownerUserId) ?: throw SimpleOneFailure.MissingCredentials
        if (expectedSession != null && session != expectedSession) throw CancellationException("SimpleOne session changed")
        val fingerprint = simpleOneSessionFingerprint(session)
        val owner = detailCacheScope(session)
        val task = detailMutex.withLock {
            val stored = supplementalCache.readDetail(owner, request.id)
            val cached = stored?.takeIf { it.matches(request, fingerprint, requiresCurrentVersion) }
            if (!force && cached != null && nowEpochMillis() - cached.cachedAtEpochMillis in 0 until DETAIL_CACHE_LIFETIME_MILLIS) {
                return withCurrentSession(ownerUserId, session) { cached.request.mergeMissing(request).copy(source = request.source) }
            }

            // Version is authoritative; for records without a version include all list fields.
            val identity = if (request.sysUpdatedAt.isNotBlank()) SimpleOneRequest(request.sysId, "", sysUpdatedAt = request.sysUpdatedAt) else request
            val key = DetailKey(ownerUserId, fingerprint, identity, requiresCurrentVersion && request.sysUpdatedAt.isBlank())
            detailTasks[key] ?: detailScope.async(start = CoroutineStart.LAZY) {
                try {
                    val detailed = api.requestDetails(request, session.authKey).mergeMissing(request)
                    if (detailed.id != request.id || detailed.number != request.number) throw SimpleOneFailure.InvalidResponse
                    supplementalCache.saveDetail(owner, SimpleOneDetailCacheEntry(detailed, nowEpochMillis(), fingerprint)) {
                        commit -> withCurrentSession(ownerUserId, session, commit)
                    }
                    detailed
                } catch (error: SimpleOneFailure.Unauthorized) {
                    sessionMutex.withLock {
                        if (storedSession(ownerUserId) == session) withContext(Dispatchers.IO) { sessionStore.clear(ownerUserId) }
                    }
                    throw error
                } catch (error: CancellationException) { throw error
                } catch (error: Exception) {
                    withCurrentSession(ownerUserId, session) { cached?.request ?: throw error }
                } finally {
                    val taskJob = currentCoroutineContext()[Job]
                    withContext(NonCancellable) {
                        detailMutex.withLock { if (detailTasks[key] === taskJob) detailTasks.remove(key) }
                    }
                }
            }.also { detailTasks[key] = it; it.start() }
        }
        // A card leaving composition only cancels its wait, never the shared network request.
        val detailed = task.await()
        return withCurrentSession(ownerUserId, session) { detailed.mergeMissing(request).copy(source = request.source) }
    }

    suspend fun signOut(ownerUserId: String) {
        sessionMutex.withLock {
            generations[ownerUserId] = (generations[ownerUserId] ?: 0L) + 1
            withContext(Dispatchers.IO) { sessionStore.clear(ownerUserId) }
        }
        detailMutex.withLock { detailTasks.filterKeys { it.owner == ownerUserId }.values.forEach { it.cancel() } }
    }

    companion object {
        private const val DETAIL_CACHE_LIFETIME_MILLIS = 24L * 60 * 60 * 1_000
    }
}

internal fun simpleOneOwnerScope(ownerUserId: String, simpleOneUserId: String): String =
    "simpleone-owner-v1:${ownerUserId.length}:$ownerUserId$simpleOneUserId"

internal fun simpleOneSessionFingerprint(session: StoredSimpleOneSession): String = java.security.MessageDigest.getInstance("SHA-256")
    .digest((if (session.generation.isEmpty()) "${session.ownerUserId.length}:${session.ownerUserId}${session.authKey}"
        else "${session.generation}:${session.ownerUserId.length}:${session.ownerUserId}${session.authKey}").toByteArray()).joinToString("") { "%02x".format(it) }

internal fun closedSyncTimestamp(value: String): String? {
    if (!value.matches(Regex("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}"))) return null
    return runCatching {
        java.time.LocalDateTime.parse(value, java.time.format.DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss")
            .withResolverStyle(java.time.format.ResolverStyle.STRICT))
        value
    }.getOrNull()
}
