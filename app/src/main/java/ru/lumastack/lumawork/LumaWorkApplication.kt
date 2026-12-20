package ru.lumastack.lumawork

import android.app.Application
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import ru.lumastack.lumawork.data.analytics.*
import ru.lumastack.lumawork.data.ftp.FtpTransferJobService
import kotlinx.serialization.json.Json
import ru.lumastack.lumawork.data.auth.AuthRepository
import ru.lumastack.lumawork.data.auth.OkHttpAuthApi
import ru.lumastack.lumawork.data.auto.AutoRepository
import ru.lumastack.lumawork.data.auto.FileAutoCache
import ru.lumastack.lumawork.data.auto.OkHttpAutoApi
import ru.lumastack.lumawork.data.auto.VehicleImageRepository
import ru.lumastack.lumawork.data.backpack.BackpackImageRepository
import ru.lumastack.lumawork.data.backpack.BackpackPhotoRepository
import ru.lumastack.lumawork.data.backpack.BackpackRepository
import ru.lumastack.lumawork.data.backpack.FileBackpackCache
import ru.lumastack.lumawork.data.backpack.FileBackpackPhotoCatalogCache
import ru.lumastack.lumawork.data.coordination.CoordinationRepository
import ru.lumastack.lumawork.data.coordination.FileCoordinationCache
import ru.lumastack.lumawork.data.employees.EmployeeRepository
import ru.lumastack.lumawork.data.workschedule.WorkScheduleRepository
import ru.lumastack.lumawork.data.workschedule.FileWorkScheduleCache
import ru.lumastack.lumawork.data.fuel.FileFuelCache
import ru.lumastack.lumawork.data.fuel.FuelRepository
import ru.lumastack.lumawork.data.fuel.OkHttpFuelApi
import ru.lumastack.lumawork.data.employees.FileEmployeeCache
import ru.lumastack.lumawork.data.session.EncryptedSessionStore
import ru.lumastack.lumawork.data.session.SharedPreferencesEmailStore
import ru.lumastack.lumawork.data.route.OkHttpRouteApi
import ru.lumastack.lumawork.data.route.RouteRepository
import ru.lumastack.lumawork.data.route.SharedPreferencesRouteCache
import ru.lumastack.lumawork.data.simpleone.EncryptedSimpleOneSessionStore
import ru.lumastack.lumawork.data.simpleone.FileSimpleOneSupplementalCache
import ru.lumastack.lumawork.data.simpleone.OkHttpSimpleOneApi
import ru.lumastack.lumawork.data.simpleone.SharedPreferencesSimpleOneCache
import ru.lumastack.lumawork.data.simpleone.SimpleOneRepository
import ru.lumastack.lumawork.data.timereport.FileTimeReportCache
import ru.lumastack.lumawork.data.timereport.TimeReportRepository
import ru.lumastack.lumawork.data.wiki.FileWikiCache
import ru.lumastack.lumawork.data.wiki.OkHttpWikiApi
import ru.lumastack.lumawork.data.wiki.WikiRepository
import ru.lumastack.lumawork.data.ftp.FileFtpCache
import ru.lumastack.lumawork.data.ftp.FtpTransfers
import ru.lumastack.lumawork.data.ftp.FileFtpTransferStore
import ru.lumastack.lumawork.data.ftp.AndroidFtpTransferGateway
import ru.lumastack.lumawork.data.ftp.FtpRepository
import ru.lumastack.lumawork.data.ftp.OkHttpFtpApi
import ru.lumastack.lumawork.data.salary.FileSalaryCache
import ru.lumastack.lumawork.data.salary.OkHttpSalaryApi
import ru.lumastack.lumawork.data.salary.SalaryRepository
import ru.lumastack.lumawork.data.feedback.FeedbackRepository
import ru.lumastack.lumawork.data.feedback.FileFeedbackCache
import ru.lumastack.lumawork.data.feedback.OkHttpFeedbackApi
import ru.lumastack.lumawork.data.admin.AdminRepository
import ru.lumastack.lumawork.data.admin.FileAdminCache
import ru.lumastack.lumawork.data.admin.OkHttpAdminApi

open class LumaWorkApplication : Application() {
    // Activity startup awaits this on IO; background services share the same instance.
    val container: AppContainer by lazy(::createContainer)

    protected open fun createContainer(): AppContainer = AppContainer(this)

    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.LOCAL_ONLY) return
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try { container.ftpTransfers.revokeUnauthorized(); if (container.ftpTransfers.hasPendingFolderCopies()) FtpTransferJobService.schedule(this@LumaWorkApplication) }
            catch (_: Exception) { /* The FTP screen reports cache errors when opened. */ }
        }
    }
}

class AppContainer(
    private val application: Application,
    simpleOneOverride: ru.lumastack.lumawork.data.simpleone.SimpleOneApi? = null,
    ftpOverride: ru.lumastack.lumawork.data.ftp.FtpTransferGateway? = null,
) {
    private val protectedWorkScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        encodeDefaults = true
    }

    val authRepository = AuthRepository(
        api = OkHttpAuthApi(BuildConfig.API_ORIGIN, deviceHeaders = appDeviceHeaders(application)),
        sessionStore = EncryptedSessionStore(application, json),
        emailStore = SharedPreferencesEmailStore(application),
        forgetSimpleOneAccount = { owner -> simpleOneSessionStore.forget(owner) },
        clearSimpleOneSession = { owner -> simpleOneSessionStore.clear(owner) },
    )

    val autoRepository = AutoRepository(
        api = OkHttpAutoApi(BuildConfig.API_ORIGIN, json),
        cache = FileAutoCache(application, json),
    )
    val vehicleImageRepository = VehicleImageRepository(application)

    val routeRepository = RouteRepository(
        api = OkHttpRouteApi(BuildConfig.API_ORIGIN, json = json),
        cache = SharedPreferencesRouteCache(application, json),
    )

    val fuelRepository = FuelRepository(
        api = OkHttpFuelApi(BuildConfig.API_ORIGIN, json),
        cache = FileFuelCache(application, json),
    )

    private val simpleOneSessionStore: EncryptedSimpleOneSessionStore = EncryptedSimpleOneSessionStore(application, json) {
        simpleOneAccess.sessionChanged()
        protectedWorkScope.launch { ftpTransfers.revokeUnauthorized() }
    }
    val simpleOneAccess: ru.lumastack.lumawork.data.simpleone.SimpleOneAccess = ru.lumastack.lumawork.data.simpleone.SimpleOneAccess(
        { authRepository.session?.user?.id }, simpleOneSessionStore::read, simpleOneSessionStore::clear,
    )
    fun protectedHttpClient(readSeconds: Long = 60) = appHttpBuilder()
        .connectTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(readSeconds, java.util.concurrent.TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false)
        .apply { interceptors().add(0, ru.lumastack.lumawork.data.simpleone.SimpleOneAccessInterceptor(simpleOneAccess)) }.build()

    private fun personalState(collection: String) = ru.lumastack.lumawork.data.personal.PersonalStateRepository(
        collection, ru.lumastack.lumawork.data.personal.FilePersonalStateCache(application, json, collection),
        ru.lumastack.lumawork.data.personal.OkHttpPersonalStateApi(BuildConfig.API_ORIGIN, json, protectedHttpClient()),
        { owner -> authRepository.session?.takeIf { it.user.id == owner && simpleOneAccess.isAuthorized(owner) }?.token },
        protectedWorkScope,
    )
    private val backpackLocations = personalState("backpack-locations")
    private val ftpFavorites = personalState("ftp-favorites")

    val wikiRepository = WikiRepository(
        api = OkHttpWikiApi("${BuildConfig.API_ORIGIN}/api/v2/wiki", { authRepository.session?.token.orEmpty() }, json, protectedHttpClient()),
        cache = FileWikiCache(application, json),
        access = simpleOneAccess,
    )

    internal val ftpTransferGateway = AndroidFtpTransferGateway(application, BuildConfig.API_ORIGIN, simpleOneAccess)
    val ftpTransfers = FtpTransfers(FileFtpTransferStore(application, json), ftpOverride ?: ftpTransferGateway, simpleOneAccess)
    val ftpRepository = FtpRepository(
        api = OkHttpFtpApi(BuildConfig.API_ORIGIN, json, protectedHttpClient()),
        cache = FileFtpCache(application, json),
        personalState = ftpFavorites,
        transfers = ftpTransfers,
        access = simpleOneAccess,
    )

    init {
        protectedWorkScope.launch {
            authRepository.sessionChanges.collect { ftpTransfers.revokeUnauthorized() }
        }
    }

    val salaryRepository = SalaryRepository(
        api = OkHttpSalaryApi(BuildConfig.API_ORIGIN, json),
        cache = FileSalaryCache(application, json),
    )

    val feedbackRepository = FeedbackRepository(
        api = OkHttpFeedbackApi(BuildConfig.API_ORIGIN, json),
        cache = FileFeedbackCache(application, json),
    )

    val adminRepository = AdminRepository(
        api = OkHttpAdminApi(BuildConfig.API_ORIGIN, json),
        cache = FileAdminCache(application, json),
    )

    private val simpleOneApi = simpleOneOverride ?: OkHttpSimpleOneApi(BuildConfig.SIMPLEONE_API_ORIGIN, json = json)

    private fun statisticsIdentity(): StatisticsIdentity? {
        val session = authRepository.session ?: return null
        val so = runCatching { simpleOneAccess.require(session.user.id) }.getOrNull() ?: return null
        return StatisticsIdentity(session.user.id, session.token,
            ru.lumastack.lumawork.data.simpleone.simpleOneSessionFingerprint(so))
    }
    private val statisticsApi = OkHttpWorkStatisticsApi(BuildConfig.API_ORIGIN, protectedHttpClient(),
        onAuthFailure = { token -> if (authRepository.session?.token == token) authRepository.clearSession() })
    val workStatistics = WorkStatisticsSyncCoordinator(statisticsApi,
        WorkStatisticsSourceIndex(java.io.File(application.noBackupFilesDir, "work-statistics"), json),
        ::statisticsIdentity, protectedWorkScope)
    val leaderboardAccess = LeaderboardAccessRepository(statisticsApi,
        { authRepository.session?.let { it.user.id to it.token } })
    val leaderboardRepository = LeaderboardRepository(statisticsApi,
        FileLeaderboardCache(java.io.File(application.noBackupFilesDir, "leaderboard"), json), leaderboardAccess,
        ::statisticsIdentity, protectedWorkScope)

    val simpleOneRepository = SimpleOneRepository(
        api = simpleOneApi,
        sessionStore = simpleOneSessionStore,
        cache = SharedPreferencesSimpleOneCache(application, json),
        supplementalCache = FileSimpleOneSupplementalCache(application, json),
        workStatistics = workStatistics,
        isCurrentAppOwner = { authRepository.session?.user?.id == it },
    )

    val coordinationGroupClosedRepository = ru.lumastack.lumawork.data.coordination.CoordinationGroupClosedRequestsRepository(
        simpleOneApi, simpleOneSessionStore,
        ru.lumastack.lumawork.data.coordination.FileCoordinationGroupClosedRequestsCache(application, json),
        CoroutineScope(SupervisorJob() + Dispatchers.IO),
    )
    val coordinationRepository = CoordinationRepository(
        api = simpleOneApi,
        sessionStore = simpleOneSessionStore,
        cache = FileCoordinationCache(application, json),
        groupClosedRepository = coordinationGroupClosedRepository,
    )

    val timeReportRepository = TimeReportRepository(
        api = simpleOneApi,
        sessionStore = simpleOneSessionStore,
        cache = FileTimeReportCache(application, json),
    )

    val backpackRepository = BackpackRepository(
        api = simpleOneApi,
        sessionStore = simpleOneSessionStore,
        cache = FileBackpackCache(application, json),
        personalState = backpackLocations,
    )

    val backpackPhotoRepository = BackpackPhotoRepository(
        origin = BuildConfig.API_ORIGIN,
        cache = FileBackpackPhotoCatalogCache(application, json),
        equipmentCache = FileBackpackPhotoCatalogCache(application, json, "equipment-photo-catalog.json"),
        json = json,
    )

    val backpackImageRepository = BackpackImageRepository(application)

    val workScheduleRepository = WorkScheduleRepository(
        api = simpleOneApi,
        sessionStore = simpleOneSessionStore,
        cache = FileWorkScheduleCache(application, json),
    )

    val employeeRepository = EmployeeRepository(
        api = simpleOneApi,
        sessionStore = simpleOneSessionStore,
        cache = FileEmployeeCache(application, json),
    )
    init {
        protectedWorkScope.launch {
            var previous: Pair<Pair<String, String>?, String?>? = null
            combine(authRepository.sessionChanges.map { it?.let { s -> s.user.id to s.token } }.distinctUntilChanged(),
                simpleOneAccess.changes) { account, _ -> account to statisticsIdentity()?.fingerprint }
                .collectLatest { current ->
                    val old = previous
                    previous = current
                    if (current.first == null || old != null && old != current) {
                        if (old?.first != current.first || current.first == null) leaderboardAccess.clear()
                        leaderboardRepository.clear()
                        workStatistics.clear()
                    }
                    if (current.first != null) { leaderboardAccess.refresh(); workStatistics.resumePending() }
                }
        }
        protectedWorkScope.launch {
            while (kotlinx.coroutines.currentCoroutineContext().isActive) {
                val foreground = android.app.ActivityManager.RunningAppProcessInfo().also { android.app.ActivityManager.getMyMemoryState(it) }
                    .importance == android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
                val owner = authRepository.session?.user?.id
                if (foreground && owner != null && simpleOneAccess.isAuthorized(owner)) {
                    backpackLocations.synchronize(owner)
                    ftpFavorites.synchronize(owner)
                }
                kotlinx.coroutines.delay(30_000)
            }
        }
        protectedWorkScope.launch {
            leaderboardAccess.state.collect { if (it.enabled == false) leaderboardRepository.clear() }
        }
    }

}

private fun appDeviceHeaders(application: Application): Map<String, String> {
    val preferences = application.getSharedPreferences("app-device-identity", android.content.Context.MODE_PRIVATE)
    val deviceId = preferences.getString("id", null)?.takeIf { runCatching { java.util.UUID.fromString(it) }.isSuccess }
        ?: java.util.UUID.randomUUID().toString().also { preferences.edit().putString("id", it).apply() }
    fun ascii(value: String) = value.filter { it.code in 32..126 }.trim().take(120)
    return mapOf(
        "X-LumaWork-Device-ID" to deviceId,
        "X-LumaWork-Device-Model" to ascii("${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}").ifEmpty { "Android" },
        "X-LumaWork-Device-OS" to ascii("Android ${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT})"),
        "X-LumaWork-Device-Platform" to "Android",
        "X-LumaWork-Version" to BuildConfig.VERSION_NAME,
        "X-LumaWork-Build" to BuildConfig.VERSION_CODE.toString(),
    )
}
