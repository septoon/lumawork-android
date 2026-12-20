package ru.lumastack.lumawork.demo

import android.app.Activity
import android.app.ActivityManager
import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.lumastack.lumawork.AppContainer
import ru.lumastack.lumawork.LocalHttpTransport
import ru.lumastack.lumawork.LumaWorkApplication
import ru.lumastack.lumawork.ui.auth.AuthContent
import ru.lumastack.lumawork.ui.auth.AuthViewModel
import ru.lumastack.lumawork.domain.coordination.CoordinationRegion
import ru.lumastack.lumawork.ui.coordination.LocalGroupArchiveRegion
import ru.lumastack.lumawork.ui.profile.LocalProfileVehicleImage
import ru.lumastack.lumawork.ui.shell.AppDestination
import ru.lumastack.lumawork.ui.shell.LocalDestinationPreview
import ru.lumastack.lumawork.ui.shell.LocalScreenSelection
import ru.lumastack.lumawork.ui.theme.LumaWorkTheme
import ru.lumastack.lumawork.ui.update.LocalUpdateCheck

internal class DemoApplication : LumaWorkApplication() {
    val demo = DemoState()
    val documents by lazy { DemoDocuments(this) }
    val simpleOne by lazy { DemoSimpleOne(demo) }

    override fun onCreate() {
        LocalHttpTransport.interceptor = DemoHttp(demo, documents)
        super.onCreate()
    }

    override fun createContainer() = AppContainer(this, simpleOne, DemoFtpGateway(this, documents))
}

internal class DemoActivity : ComponentActivity() {
    private val demoApp get() = application as DemoApplication
    private val demo get() = demoApp.demo
    private val prefs by lazy { getSharedPreferences("training-controls", MODE_PRIVATE) }
    private val selection = MutableSharedFlow<AppDestination>(replay = 1, extraBufferCapacity = 1)
    private var panel by mutableStateOf(false)
    private var hidden by mutableStateOf(false)
    private var ready by mutableStateOf(false)
    private var offline by mutableStateOf(false)
    private var groupFixture by mutableStateOf(false)
    private var showUpdate by mutableStateOf(false)
    private var preparedUpdate by mutableStateOf(false)
    private var external by mutableStateOf<String?>(null)
    private var resetConfirmation by mutableStateOf(false)
    private var pendingPicker by mutableStateOf<Picker?>(null)
    private var controlsRevision by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (resources.configuration.smallestScreenWidthDp < 600) requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        groupFixture = prefs.getBoolean("group-fixture", false)
        demo.ranking = prefs.getBoolean("ranking", true)
        demo.admin = prefs.getBoolean("admin", false)
        demo.fallbackRun = prefs.getInt("fallback-run", 0)
        demo.mode = DemoMode.entries.firstOrNull { it.name == prefs.getString("mode", null) } ?: DemoMode.Normal
        demo.emptyGsm = prefs.getBoolean("empty-gsm", false)
        offline = demo.mode == DemoMode.Offline
        AppDestination.entries.firstOrNull { it.name == intent.getStringExtra("scene") }?.let(selection::tryEmit)
        setContent { Content() }
        loadSession()
    }

    private fun loadSession() = lifecycleScope.launch {
        val issue = withContext(Dispatchers.IO) {
            runCatching {
                val container = demoApp.container
                if (!prefs.getBoolean("show-login", false)) {
                    if (container.authRepository.session == null) container.authRepository.verifyCode(DEMO_EMAIL, DEMO_CODE)
                    if (!prefs.getBoolean("show-so", false) && container.simpleOneRepository.storedSession(DEMO_OWNER) == null) {
                        container.simpleOneRepository.authenticate(DEMO_OWNER, DEMO_SO_LOGIN, DEMO_SO_PASSWORD)
                    }
                }
            }.exceptionOrNull()
        }
        ready = true
        if (issue != null) external = "Не удалось подготовить учебный профиль. Используйте «Сбросить учебные данные»."
    }

    @Composable
    private fun Content() {
        LumaWorkTheme {
            Box(Modifier.fillMaxSize()) {
                if (ready) {
                    val container = demoApp.container
                    val vm: AuthViewModel = viewModel(key = "training-auth", factory = AuthViewModel.factory(container.authRepository))
                    val auth by vm.state.collectAsStateWithLifecycle()
                    val openUpdate = { preparedUpdate = false; showUpdate = true }
                    val uriHandler = remember { object : UriHandler {
                        override fun openUri(uri: String) {
                            external = if (uri == "$DEMO_ORIGIN/pamyatka") "Учебная памятка открыта локально. Сайт и браузер не запускались."
                            else "Внешняя ссылка отключена в учебной сборке."
                        }
                    } }
                    CompositionLocalProvider(
                        LocalScreenSelection provides selection,
                        LocalDestinationPreview provides { destination -> DemoDestinationPreview(destination, demo.mode) },
                        LocalUpdateCheck provides openUpdate,
                        LocalProfileVehicleImage provides DEMO_CAR_URL,
                        LocalGroupArchiveRegion provides CoordinationRegion.Simferopol.takeIf { groupFixture },
                        LocalUriHandler provides uriHandler,
                    ) {
                        AuthScene(container, vm, auth.copy(isOffline = offline))
                    }
                } else CircularProgressIndicator(Modifier.align(Alignment.Center))
                if (!hidden) {
                    FilledTonalButton(onClick = { panel = true },
                        modifier = Modifier.align(Alignment.BottomEnd).navigationBarsPadding().padding(8.dp)) {
                        Text("Демо")
                    }
                }
            }
            if (panel) key(controlsRevision) { Controls() }
            external?.let { notice ->
                AlertDialog(onDismissRequest = { external = null }, title = { Text("Учебная сборка") },
                    text = { Text(notice) }, confirmButton = { TextButton(onClick = { external = null }) { Text("Закрыть") } })
            }
            if (showUpdate) AlertDialog(onDismissRequest = { showUpdate = false },
                title = { Text("Обновление 0.2.1 · учебное окно") },
                text = { Text(if (preparedUpdate) "Учебное состояние после загрузки. Установка отключена."
                    else "В этом примере обновлены лента новостей и расчёт дневного пробега. Реальный APK не загружается.") },
                confirmButton = { TextButton(onClick = { preparedUpdate = true }, enabled = !preparedUpdate) {
                    Text(if (preparedUpdate) "Установить" else "Скачать")
                } }, dismissButton = { TextButton(onClick = { showUpdate = false }) { Text("Закрыть") } })
            pendingPicker?.let { PickerDialog(it) }
            if (resetConfirmation) AlertDialog(onDismissRequest = { resetConfirmation = false },
                title = { Text("Сбросить учебные данные?") },
                text = { Text("Android очистит данные только пакета ru.lumastack.lumawork.demo. После этого снова откройте «Инженер — Демо».") },
                confirmButton = { TextButton(onClick = {
                    check(packageName == "ru.lumastack.lumawork.demo")
                    resetConfirmation = false
                    getSystemService(ActivityManager::class.java).clearApplicationUserData()
                }) { Text("Сбросить") } }, dismissButton = { TextButton(onClick = { resetConfirmation = false }) { Text("Отмена") } })
        }
    }

    @Composable
    private fun AuthScene(container: AppContainer, vm: AuthViewModel, auth: ru.lumastack.lumawork.ui.auth.AuthUiState) {
        AuthContent(
            state = auth, onEmailChange = vm::onEmailChange, onCodeChange = vm::onCodeChange, onRequestCode = vm::requestCode,
            onVerifyCode = vm::verifyCode, onBackToEmail = vm::backToEmail, onResetAccess = vm::resetAccessRevoked,
            onLogout = vm::logout, authRepository = container.authRepository, routeRepository = container.routeRepository,
            simpleOneRepository = container.simpleOneRepository, leaderboardRepository = container.leaderboardRepository,
            coordinationRepository = container.coordinationRepository, timeReportRepository = container.timeReportRepository,
            backpackRepository = container.backpackRepository, backpackPhotoRepository = container.backpackPhotoRepository,
            backpackImageRepository = container.backpackImageRepository, employeeRepository = container.employeeRepository,
            workScheduleRepository = container.workScheduleRepository, autoRepository = container.autoRepository,
            vehicleImageRepository = container.vehicleImageRepository, fuelRepository = container.fuelRepository,
            wikiRepository = container.wikiRepository, ftpRepository = container.ftpRepository,
            salaryRepository = container.salaryRepository, feedbackRepository = container.feedbackRepository, adminRepository = container.adminRepository,
        )
    }

    @Composable
    private fun Controls() {
        AlertDialog(onDismissRequest = { panel = false }, title = { Text("Учебные состояния") },
            text = {
                Column(Modifier.heightIn(max = 580.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("$DEMO_EMAIL · локальный код $DEMO_CODE")
                    Text("SimpleOne · логин и пароль «ucheba»")
                    Text("Состояние загрузки", style = MaterialTheme.typography.titleSmall)
                    DemoMode.entries.forEach { mode ->
                        TextButton(onClick = { setMode(mode) }) { Text(if (demo.mode == mode) "✓ " + mode.label else mode.label) }
                    }
                    HorizontalDivider()
                    TextButton(onClick = { restart(showLogin = true) }) { Text("Показать вход по почте") }
                    TextButton(onClick = { restart(showSimpleOne = true, target = AppDestination.Requests) }) { Text("Показать вход SimpleOne") }
                    TextButton(onClick = { restart(emptyGsm = true, target = AppDestination.Home) }) { Text("Пустой ГСМ-профиль") }
                    TextButton(onClick = { restart(target = AppDestination.Home) }) { Text("Открыть заполненный профиль") }
                    TextButton(onClick = {
                        demo.ranking = !demo.ranking
                        prefs.edit().putBoolean("ranking", demo.ranking).apply()
                        lifecycleScope.launch { demoApp.container.leaderboardAccess.refresh() }
                        controlsRevision++
                    }) { Text(if (demo.ranking) "Рейтинг: доступ включён" else "Рейтинг: доступ выключен") }
                    TextButton(onClick = {
                        demo.admin = !demo.admin
                        prefs.edit().putBoolean("admin", demo.admin).apply()
                        lifecycleScope.launch { demoApp.container.authRepository.restoreSession() }
                        controlsRevision++
                    }) { Text(if (demo.admin) "Роль: учебный администратор" else "Роль: инженер") }
                    HorizontalDivider()
                    TextButton(onClick = {
                        groupFixture = !groupFixture
                        prefs.edit().putBoolean("group-fixture", groupFixture).apply()
                        selection.tryEmit(AppDestination.Coordination)
                        panel = false
                    }) { Text(if (groupFixture) "Вернуть архив по городу профиля" else "Учебный регион архива группы") }
                    Text("Перейти к экрану", style = MaterialTheme.typography.titleSmall)
                    AppDestination.entries.filter { it != AppDestination.Feedback && (!it.adminOnly || demo.admin) }.forEach { destination ->
                        TextButton(onClick = { selection.tryEmit(destination); panel = false }) { Text(destination.title) }
                    }
                    TextButton(onClick = { external = "Учебный пример уведомления\nНовая активная заявка DEMO-1001"; panel = false }) {
                        Text("Учебный текст уведомления")
                    }
                    TextButton(onClick = { panel = false; resetConfirmation = true }) { Text("Сбросить учебные данные") }
                }
            },
            confirmButton = { TextButton(onClick = { panel = false }) { Text("Закрыть") } },
            dismissButton = { TextButton(onClick = { hidden = true; panel = false }) { Text("Скрыть кнопку · вернуть громкостью +") } },
        )
    }

    private fun setMode(mode: DemoMode) {
        val usedFallback = demo.mode == DemoMode.Fallback
        demo.mode = mode
        offline = mode == DemoMode.Offline
        if (mode == DemoMode.Fallback) demo.fallbackRun++
        prefs.edit().putString("mode", mode.name).putInt("fallback-run", demo.fallbackRun).apply()
        panel = false
        if (mode == DemoMode.Fallback || usedFallback) restart(target = AppDestination.Requests, keepMode = true)
    }

    private fun restart(showLogin: Boolean = false, showSimpleOne: Boolean = false, emptyGsm: Boolean = false,
        target: AppDestination = AppDestination.Home, keepMode: Boolean = false) {
        panel = false
        val intent = Intent(this, DemoActivity::class.java).putExtra("scene", target.name)
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                val container = demoApp.container
                container.authRepository.clearSession()
                if (emptyGsm) getSharedPreferences("gsm-onboarding", MODE_PRIVATE).edit().remove(DEMO_OWNER).apply()
                prefs.edit().putBoolean("show-login", showLogin).putBoolean("show-so", showSimpleOne)
                    .putBoolean("empty-gsm", emptyGsm)
                    .putString("mode", if (keepMode) demo.mode.name else DemoMode.Normal.name).apply()
            }
            finish()
            startActivity(intent, null)
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP && hidden) {
            if (event.action == KeyEvent.ACTION_UP) { hidden = false; panel = true }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun startActivity(intent: Intent?, options: Bundle?) {
        if (intent?.component?.packageName == packageName && intent.component?.className == DemoActivity::class.java.name) {
            super.startActivity(intent, options)
        } else external = "Открытие внешнего приложения отключено. Учебные файлы остаются в демо."
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun startActivityForResult(intent: Intent, requestCode: Int, options: Bundle?) {
        if (intent.component == android.content.ComponentName(this, DemoActivity::class.java)) {
            super.startActivityForResult(intent, requestCode, options)
            return
        }
        val action = intent.action.orEmpty()
        when {
            action == Intent.ACTION_CREATE_DOCUMENT -> {
                val filename = intent.getStringExtra(Intent.EXTRA_TITLE) ?: "Учебный экспорт.xlsx"
                val uri = demoApp.documents.uri(filename, ByteArray(0))
                window.decorView.post {
                    activityResultRegistry.dispatchResult(requestCode, Activity.RESULT_OK, Intent().setData(uri))
                    external = "Сохранение выполняется внутри учебной сборки."
                }
            }
            action in setOf(Intent.ACTION_OPEN_DOCUMENT, Intent.ACTION_GET_CONTENT, "android.provider.action.PICK_IMAGES",
                "androidx.activity.result.contract.action.PICK_IMAGES") -> {
                val types = intent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)?.toList().orEmpty() + listOfNotNull(intent.type)
                pendingPicker = Picker(requestCode, types, intent.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false))
            }
            else -> {
                external = "Для этого действия нужно системное приложение, камера или внешний сервис."
                if (requestCode >= 0) window.decorView.post { activityResultRegistry.dispatchResult(requestCode, Activity.RESULT_CANCELED, null) }
            }
        }
    }

    private data class Picker(val request: Int, val types: List<String>, val multiple: Boolean)

    @Composable
    private fun PickerDialog(picker: Picker) {
        val items = remember(picker) {
            val files = arrayListOf<Pair<String, () -> ByteArray>>()
            if (picker.types.any { it.contains("spreadsheet") || it == "*/*" || it == "application/octet-stream" }) {
                files.add("Учебный ГСМ.xlsx" to { demoApp.documents.gsWorkbook(demo) })
                files.add("Учебный архив заявок.xlsx" to { ru.lumastack.lumawork.data.simpleone.ClosedRequestsXlsxExport.create(demoApp.simpleOne.closed) })
                files.add("Учебные трудозатраты.xlsx" to { demoApp.simpleOne.timeWorkbook() })
            }
            if (picker.types.any { it.startsWith("image/") || it == "*/*" }) files.add("Учебная обложка.png" to { demoApp.documents.cover })
            if (picker.types.any { it == "*/*" || it == "application/pdf" || it == "application/octet-stream" })
                files.add("Учебный документ.pdf" to { demoApp.documents.pdf })
            files
        }
        fun cancel() { pendingPicker = null; activityResultRegistry.dispatchResult(picker.request, Activity.RESULT_CANCELED, null) }
        AlertDialog(onDismissRequest = ::cancel, title = { Text("Учебные файлы") },
            text = {
                Column {
                    if (items.isEmpty()) Text("Для запрошенного формата учебный файл не подготовлен.")
                    items.forEach { (name, bytes) ->
                        TextButton(onClick = {
                            pendingPicker = null
                            lifecycleScope.launch {
                                val uri = withContext(Dispatchers.IO) { demoApp.documents.uri(name, bytes()) }
                                val data = Intent().setData(uri)
                                if (picker.multiple) data.clipData = android.content.ClipData.newRawUri(name, uri)
                                activityResultRegistry.dispatchResult(picker.request, Activity.RESULT_OK, data)
                            }
                        }) { Text(name) }
                    }
                }
            }, confirmButton = { TextButton(onClick = ::cancel) { Text("Отмена") } })
    }
}
