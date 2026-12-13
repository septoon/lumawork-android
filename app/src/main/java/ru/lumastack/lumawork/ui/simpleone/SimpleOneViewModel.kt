package ru.lumastack.lumawork.ui.simpleone

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ru.lumastack.lumawork.domain.requests.ClosedRequestsAnalytics
import ru.lumastack.lumawork.domain.requests.buildClosedRequestsAnalytics
import ru.lumastack.lumawork.domain.requests.ClosedRequestsItem
import ru.lumastack.lumawork.domain.requests.prepareClosedRequests
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import ru.lumastack.lumawork.domain.simpleone.ClosedRequestsSyncScope
import ru.lumastack.lumawork.domain.requests.closedEffectiveTime
import ru.lumastack.lumawork.data.simpleone.SimpleOneFailure
import ru.lumastack.lumawork.data.simpleone.SimpleOneRepository
import ru.lumastack.lumawork.domain.simpleone.ActiveRequestsSortOrder
import ru.lumastack.lumawork.domain.simpleone.ActiveRequestsStatusFilter
import ru.lumastack.lumawork.domain.simpleone.ClosedSimpleOneArchive
import ru.lumastack.lumawork.domain.simpleone.RequestsMode
import ru.lumastack.lumawork.domain.simpleone.SimpleOneRequest
import ru.lumastack.lumawork.domain.simpleone.SimpleOneSnapshot

data class SimpleOneUiState(
    val username: String = "",
    val password: String = "",
    val snapshot: SimpleOneSnapshot = SimpleOneSnapshot(),
    val closedArchive: ClosedSimpleOneArchive = ClosedSimpleOneArchive(),
    val closedArchiveItems: List<ClosedRequestsItem> = emptyList(),
    val closedAnalytics: ClosedRequestsAnalytics = ClosedRequestsAnalytics(),
    val mode: RequestsMode = RequestsMode.Active,
    val searchQuery: String = "",
    val statusFilter: ActiveRequestsStatusFilter = ActiveRequestsStatusFilter.All,
    val sortOrder: ActiveRequestsSortOrder = ActiveRequestsSortOrder.RegisteredAt,
    val selectedRequest: SimpleOneRequest? = null,
    val isInitializing: Boolean = true,
    val isRestoringClosedArchive: Boolean = false,
    val hydratingRequestIds: Set<String> = emptySet(),
    val isResolvingUser: Boolean = false,
    val initialArchiveReady: Boolean = false,
    val initialLoadRequested: Boolean = false,
    val showConnection: Boolean = false,
    val isOffline: Boolean = false,
    val isAuthorized: Boolean = false,
    val sessionRevision: Long = 0,
    val isLoading: Boolean = false,
    val isClosedLoading: Boolean = false,
    val closedSyncProgressText: String? = null,
    val hasLoadedClosedArchive: Boolean = false,
    val isDetailLoading: Boolean = false,
    val notice: String? = null,
    val errorMessage: String? = null,
    val detailErrorMessage: String? = null,
    val closedErrorMessage: String? = null,
) {
    val isRefreshingActive: Boolean get() = isLoading || hydratingRequestIds.isNotEmpty()
    val activeRequests: List<SimpleOneRequest>
        get() = snapshot.activeRequests
}

class SimpleOneViewModel(
    private val repository: SimpleOneRepository,
    private val ownerUserId: String,
    startOffline: Boolean,
    private val nowEpochMillis: () -> Long = System::currentTimeMillis,
) : ViewModel() {
    private val mutableState = MutableStateFlow(SimpleOneUiState(isOffline = startOffline))
    private val isOffline: Boolean get() = state.value.isOffline
    val state: StateFlow<SimpleOneUiState> = mutableState.asStateFlow()
    private var activeJob: Job? = null
    private var archiveJob: Job? = null
    private var archiveRestoreJob: Job? = null
    private val archiveMutations = mutableSetOf<Job>()
    private var detailJob: Job? = null
    private var detailRevision = 0L
    private var authJob: Job? = null
    private var logoutJob: Job? = null
    private var identityJob: Job? = null
    @Volatile private var sessionEpoch = 0L
    private var lastWideAttemptAt: Long? = null
    private var statusFilterEdited = false

    init {
        restore()
    }

    private var detached = false

    fun detach() {
        detached = true
        clearProtectedState()
    }

    fun attach() {
        if (!detached) return
        detached = false
        restore()
    }

    fun updateOffline(offline: Boolean) {
        if (offline == isOffline) return
        mutableState.update { it.copy(isOffline = offline) }
        if (offline) {
            activeJob?.cancel()
            archiveJob?.cancel()
            identityJob?.cancel()
            authJob?.cancel()
            detailJob?.cancel()
            mutableState.update { it.copy(isLoading = false, isResolvingUser = false,
                isDetailLoading = false, hydratingRequestIds = emptySet(), showConnection = false) }
        }
    }

    fun updateUsername(value: String) { mutableState.update { it.copy(username = value, errorMessage = null) } }
    fun updatePassword(value: String) { mutableState.update { it.copy(password = value, errorMessage = null) } }
    fun updateSearchQuery(value: String) { mutableState.update { it.copy(searchQuery = value) } }
    fun updateStatusFilter(value: ActiveRequestsStatusFilter) {
        statusFilterEdited = true
        repository.saveStatusFilter(ownerUserId, value)
        mutableState.update { it.copy(statusFilter = value) }
    }
    fun updateSortOrder(value: ActiveRequestsSortOrder) { mutableState.update { it.copy(sortOrder = value) } }
    fun updateMode(value: RequestsMode) {
        closeRequest()
        mutableState.update { it.copy(mode = value) }
    }

    fun initialLoad() {
        val state = state.value
        if (state.isInitializing || state.isRefreshingActive) return
        if (isOffline) {
            mutableState.update { it.copy(initialLoadRequested = true, errorMessage = "Для загрузки заявок требуется подключение к сети.") }
        } else if (!state.isAuthorized) {
            mutableState.update { it.copy(initialLoadRequested = true, showConnection = true, errorMessage = null) }
        } else refreshActiveRequests()
    }

    fun dismissConnection() { mutableState.update { it.copy(showConnection = false, password = "", errorMessage = null) } }

    fun signIn() = signIn(loadRequests = true)
    fun signInIdentityOnly() = signIn(loadRequests = false)

    private fun signIn(loadRequests: Boolean) {
        val state = state.value
        if (isOffline || state.isLoading || authJob?.isActive == true) return
        if (state.username.isBlank() || state.password.isBlank()) {
            mutableState.update { it.copy(errorMessage = "Укажите логин и пароль SimpleOne.") }; return
        }
        clearProtectedState(showConnection = true)
        val epoch = sessionEpoch
        mutableState.update { it.copy(isLoading = true) }
        authJob = viewModelScope.launch {
            try {
                logoutJob?.join()
                repository.signOut(ownerUserId)
                repository.authenticate(ownerUserId, state.username, state.password)
                val snapshot = repository.readSnapshot(ownerUserId)
                if (epoch != sessionEpoch) return@launch
                mutableState.update { it.copy(snapshot = snapshot ?: SimpleOneSnapshot(), isAuthorized = true,
                    isLoading = false, isRestoringClosedArchive = true, showConnection = false) }
                restoreArchive(epoch)
                if (epoch == sessionEpoch && loadRequests) refreshActiveRequests()
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (epoch == sessionEpoch) mutableState.update { it.copy(isLoading = false,
                    errorMessage = if (error is SimpleOneFailure.Unauthorized) "Проверьте логин и пароль SimpleOne." else error.userMessage()) }
            }
        }
    }

    fun ensureCurrentUser() {
        val current = state.value
        if (isOffline || !current.isAuthorized || current.isInitializing || current.snapshot.currentUser != null || identityJob?.isActive == true) return
        val epoch = sessionEpoch
        mutableState.update { it.copy(isResolvingUser = true) }
        identityJob = viewModelScope.launch {
            try {
                val snapshot = repository.resolveCurrentUser(ownerUserId)
                if (epoch == sessionEpoch) mutableState.update { it.copy(snapshot = if (it.snapshot.currentUser != null && it.snapshot.sessionFingerprint == snapshot.sessionFingerprint) it.snapshot else snapshot, isResolvingUser = false) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                if (!revokeIfUnauthorized(error, epoch)) {
                    mutableState.update { it.copy(isResolvingUser = false, errorMessage = error.userMessage()) }
                }
            }
        }
    }

    fun refresh() {
        if (state.value.mode == RequestsMode.Closed) refreshClosedRequests() else refreshActiveRequests()
    }

    fun refreshActiveRequests() {
        val state = state.value
        if (isOffline || !state.isAuthorized || state.isInitializing || state.isLoading || activeJob?.isActive == true) return
        val epoch = sessionEpoch
        mutableState.update { it.copy(isLoading = true, errorMessage = null, notice = null) }
        activeJob = viewModelScope.launch {
            try {
                val snapshot = repository.refresh(ownerUserId, mutableState.value.snapshot.takeIf { it.currentUser != null }) { snapshot, pendingIds ->
                    if (epoch == sessionEpoch) mutableState.update { current -> current.copy(
                        snapshot = snapshot, isAuthorized = true, isLoading = false, hydratingRequestIds = pendingIds,
                        selectedRequest = current.selectedRequest?.let { selected -> snapshot.activeRequests.firstOrNull { it.id == selected.id } ?: selected },
                    ) }
                }
                if (epoch == sessionEpoch) mutableState.update { it.copy(snapshot = snapshot, isAuthorized = true, isLoading = false, hydratingRequestIds = emptySet()) }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (!revokeIfUnauthorized(error, epoch)) {
                    mutableState.update { it.copy(isLoading = false, hydratingRequestIds = emptySet(), errorMessage = error.userMessage()) }
                }
            } finally {
                if (epoch == sessionEpoch) mutableState.update { it.copy(isLoading = false, hydratingRequestIds = emptySet()) }
            }
        }
    }

    fun refreshAnalytics() { loadClosedArchive(wide = true, allowRankingBaseline = true) }
    fun refreshClosedRequests() { loadClosedArchive() }
    fun refreshWholeArchive() { loadClosedArchive(wide = true) }

    fun signOut() {
        clearProtectedState()
        logoutJob = viewModelScope.launch { repository.signOut(ownerUserId) }
    }

    private fun clearProtectedState(showConnection: Boolean = false) {
        sessionEpoch++
        activeJob?.cancel(); archiveJob?.cancel(); archiveRestoreJob?.cancel(); authJob?.cancel(); detailJob?.cancel(); identityJob?.cancel()
        archiveMutations.toList().forEach { it.cancel() }
        lastWideAttemptAt = null
        mutableState.update { current ->
            SimpleOneUiState(username = current.username, mode = current.mode, statusFilter = current.statusFilter,
                sortOrder = current.sortOrder, isOffline = current.isOffline, isInitializing = false,
                sessionRevision = sessionEpoch, showConnection = showConnection)
        }
    }

    private fun revokeIfUnauthorized(error: Throwable, epoch: Long): Boolean {
        if (epoch != sessionEpoch) return true
        if (error is SimpleOneFailure.Unauthorized || error is SimpleOneFailure.MissingCredentials) {
            clearProtectedState()
            mutableState.update { it.copy(errorMessage = error.userMessage(), closedErrorMessage = error.userMessage()) }
            return true
        }
        return false
    }

    fun openRequest(request: SimpleOneRequest) {
        if (!state.value.isAuthorized) return
        detailJob?.cancel()
        val epoch = sessionEpoch
        val revision = ++detailRevision
        mutableState.update { it.copy(selectedRequest = request, isDetailLoading = !isOffline, detailErrorMessage = null) }
        if (isOffline) return
        detailJob = viewModelScope.launch {
            try {
                val detailed = repository.requestDetails(ownerUserId, request)
                if (epoch != sessionEpoch || revision != detailRevision || mutableState.value.selectedRequest?.id != request.id) return@launch
                mutableState.update { state ->
                    val current = state.activeRequests.firstOrNull { it.id == request.id }
                    val selection = state.selectedRequest
                    val stillSameVersion = selection?.sysUpdatedAt == request.sysUpdatedAt
                    state.copy(
                        snapshot = state.snapshot.copy(activeRequests = state.activeRequests.map {
                            if (it.id == detailed.id && it.sysUpdatedAt == request.sysUpdatedAt) detailed else it
                        }),
                        selectedRequest = if (stillSameVersion) detailed else current ?: selection,
                        isDetailLoading = false,
                    )
                }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (epoch == sessionEpoch && revision == detailRevision && mutableState.value.selectedRequest?.id == request.id) mutableState.update { it.copy(isDetailLoading = false,
                    isAuthorized = it.isAuthorized && error !is SimpleOneFailure.Unauthorized, detailErrorMessage = error.userMessage()) }
            } finally {
                if (epoch == sessionEpoch && revision == detailRevision && mutableState.value.selectedRequest?.id == request.id) {
                    mutableState.update { it.copy(isDetailLoading = false) }
                }
            }
        }
    }
    fun closeRequest() {
        detailRevision++
        detailJob?.cancel()
        mutableState.update { it.copy(selectedRequest = null, isDetailLoading = false, detailErrorMessage = null) }
    }
    suspend fun browserAuthKey(): String? = if (isOffline) null else repository.storedSession(ownerUserId)?.authKey
    suspend fun exportArchive(revision: Long, write: suspend (ByteArray) -> Unit) {
        if (revision != sessionEpoch || !state.value.isAuthorized) throw SimpleOneFailure.MissingCredentials
        repository.exportClosedArchive(ownerUserId) { bytes ->
            if (revision != sessionEpoch || !state.value.isAuthorized) throw SimpleOneFailure.MissingCredentials
            write(bytes)
        }
    }

    fun importArchive(revision: Long, bytes: ByteArray) {
        if (revision == sessionEpoch) mutateArchive { repository.importClosedArchive(ownerUserId, bytes) }
    }
    fun cleanupArchive(period: ru.lumastack.lumawork.domain.requests.ClosedRequestsPeriod?) = mutateArchive {
        repository.cleanupClosedArchive(ownerUserId) { request -> period == null ||
            ru.lumastack.lumawork.domain.requests.parseClosedRequestsDate(request.closedEffectiveTime())?.toLocalDate()?.let { it in period } == true }
    }
    private fun mutateArchive(block: suspend () -> ClosedSimpleOneArchive) {
        if (!state.value.isAuthorized) return
        val epoch = sessionEpoch
        val previous = archiveJob
        // A picker result has priority over network polling; explicit local changes remain ordered.
        if (previous !in archiveMutations) previous?.cancel()
        val job = viewModelScope.launch {
            archiveRestoreJob?.join()
            previous?.join()
            if (epoch != sessionEpoch) return@launch
            mutableState.update { it.copy(isClosedLoading = true, closedErrorMessage = null) }
            try {
                val archive = block()
                val prepared = prepareArchive(archive)
                if (epoch == sessionEpoch) mutableState.update { it.copy(closedArchive = archive, closedArchiveItems = prepared.items, closedAnalytics = prepared.analytics,
                    hasLoadedClosedArchive = true, initialArchiveReady = archive.isReady, isClosedLoading = false) }
            } catch (error: CancellationException) {
                if (epoch == sessionEpoch) mutableState.update { it.copy(isClosedLoading = false) }
                throw error
            }
            catch (error: Exception) { if (epoch == sessionEpoch) mutableState.update { it.copy(isClosedLoading = false, closedErrorMessage = error.userMessage()) } }
        }
        archiveJob = job
        archiveMutations += job
        job.invokeOnCompletion { archiveMutations.remove(job) }
    }

    private fun restore() {
        val epoch = sessionEpoch
        mutableState.update { it.copy(isInitializing = true) }
        archiveRestoreJob = viewModelScope.launch {
            val session = localOrNull { repository.storedSession(ownerUserId) }
            val username = session?.username ?: localOrNull { repository.rememberedUsername(ownerUserId) }.orEmpty()
            val cached = localOrNull { repository.readSnapshot(ownerUserId) }
            val statusFilter = withContext(Dispatchers.IO) { repository.rememberedStatusFilter(ownerUserId) }
            if (epoch != sessionEpoch) return@launch
            // Session and active requests must not wait for the closed archive and its analytics.
            mutableState.update { it.copy(username = username, snapshot = cached ?: it.snapshot,
                statusFilter = if (statusFilterEdited) it.statusFilter else statusFilter,
                isAuthorized = session != null, isInitializing = false, isRestoringClosedArchive = true) }
            restoreArchive(epoch)
        }
    }

    private suspend fun restoreArchive(epoch: Long) {
        val archive = localOrNull { repository.readClosedArchive(ownerUserId) }
        val prepared = archive?.let { prepareArchive(it) } ?: PreparedArchive(emptyList(), ClosedRequestsAnalytics())
        if (epoch != sessionEpoch) return
        mutableState.update { it.copy(
            closedArchive = archive ?: ClosedSimpleOneArchive(), closedArchiveItems = prepared.items,
            closedAnalytics = prepared.analytics, hasLoadedClosedArchive = archive != null,
            initialArchiveReady = archive?.isReady == true, isRestoringClosedArchive = false) }
    }

    private fun loadClosedArchive(wide: Boolean = false, allowRankingBaseline: Boolean = false) {
        val current = state.value
        if (isOffline || current.isInitializing || current.isRestoringClosedArchive || current.isClosedLoading || archiveJob?.isActive == true) return
        if (!current.isAuthorized) { mutableState.update { it.copy(showConnection = true) }; return }
        val epoch = sessionEpoch
        mutableState.update { it.copy(initialLoadRequested = true, isClosedLoading = true, closedErrorMessage = null,
            closedSyncProgressText = "Обновляю список заявок") }
        archiveJob = viewModelScope.launch {
            try {
                suspend fun publish(archive: ClosedSimpleOneArchive) {
                    val prepared = prepareArchive(archive)
                    if (epoch == sessionEpoch) mutableState.update { it.copy(closedArchive = archive,
                        closedArchiveItems = prepared.items, closedAnalytics = prepared.analytics,
                        hasLoadedClosedArchive = true, initialArchiveReady = archive.isReady) }
                }
                suspend fun sync(scope: ClosedRequestsSyncScope): ClosedSimpleOneArchive = repository.refreshClosedArchive(
                    ownerUserId, state.value.snapshot, scope,
                    allowRankingBaseline = allowRankingBaseline,
                    onArchiveUpdated = { publish(it) },
                    onProgress = { progress ->
                        if (epoch == sessionEpoch) mutableState.update { it.copy(closedSyncProgressText = progress) }
                    },
                ).also { publish(it) }
                // An interrupted wide pass must finish before a monthly pass can mark the archive complete.
                if (wide || current.closedArchive.hasPendingSync) {
                    lastWideAttemptAt = nowEpochMillis()
                    sync(ClosedRequestsSyncScope.All)
                } else {
                    val recent = sync(ClosedRequestsSyncScope.Monthly)
                    val lastWide = listOfNotNull(recent.lastWideSyncAtEpochMillis, lastWideAttemptAt).maxOrNull()
                    val now = nowEpochMillis()
                    val previousCursor = current.closedArchive.monthlyCursor ?: current.closedArchive.wideCursor
                    val newRecentChanges = repository.workStatistics != null &&
                        recent.lastWideSyncAtEpochMillis == current.closedArchive.lastWideSyncAtEpochMillis &&
                        recent.monthlyCursor?.let { previousCursor == null || it > previousCursor } == true
                    if (epoch == sessionEpoch && !isOffline &&
                        (newRecentChanges || lastWide == null || now - lastWide >= WIDE_SYNC_INTERVAL_MS)) {
                        lastWideAttemptAt = now
                        sync(ClosedRequestsSyncScope.All)
                    }
                }
            } catch (error: CancellationException) {
                if (epoch == sessionEpoch) mutableState.update { it.copy(isClosedLoading = false) }
                throw error
            }
            catch (error: Exception) {
                if (!revokeIfUnauthorized(error, epoch)) {
                    mutableState.update { it.copy(isClosedLoading = false, closedErrorMessage = error.userMessage()) }
                }
            } finally {
                if (epoch == sessionEpoch) mutableState.update { it.copy(isClosedLoading = false, closedSyncProgressText = null) }
            }
        }
    }
    // Owned by the screen model, so navigation never discards the parsed/searchable archive.
    private data class PreparedArchive(val items: List<ClosedRequestsItem>, val analytics: ClosedRequestsAnalytics)

    private suspend fun prepareArchive(archive: ClosedSimpleOneArchive): PreparedArchive {
        val current = state.value
        if (archive.requests === current.closedArchive.requests) return PreparedArchive(current.closedArchiveItems, current.closedAnalytics)
        return withContext(Dispatchers.Default) {
            if (archive.requests == current.closedArchive.requests) return@withContext PreparedArchive(current.closedArchiveItems, current.closedAnalytics)
            val items = prepareClosedRequests(archive.requests)
            PreparedArchive(items, buildClosedRequestsAnalytics(items))
        }
    }

    private suspend fun <T> localOrNull(block: suspend () -> T): T? = try { block() }
        catch (error: CancellationException) { throw error }
        catch (_: Exception) { null }

    private fun Throwable.userMessage(): String = when (this) {
        is SimpleOneFailure, is ru.lumastack.lumawork.data.simpleone.SimpleOneXlsxException -> message ?: "Не удалось загрузить данные SimpleOne."
        else -> "Не удалось загрузить или сохранить данные SimpleOne. Попробуйте ещё раз."
    }

    companion object {
        private const val WIDE_SYNC_INTERVAL_MS = 15L * 60 * 1_000
        fun factory(repository: SimpleOneRepository, ownerUserId: String, startOffline: Boolean): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = SimpleOneViewModel(repository, ownerUserId, startOffline) as T
            }
    }
}
