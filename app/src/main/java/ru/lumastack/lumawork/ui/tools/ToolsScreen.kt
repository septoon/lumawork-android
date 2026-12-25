package ru.lumastack.lumawork.ui.tools

import ru.lumastack.lumawork.ui.theme.AppFormDialog

import ru.lumastack.lumawork.ui.theme.AppContentHorizontalPadding
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import ru.lumastack.lumawork.R
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import ru.lumastack.lumawork.data.ftp.FtpRepository
import ru.lumastack.lumawork.data.tools.*
import ru.lumastack.lumawork.ui.adaptive.AppWidthClass
import ru.lumastack.lumawork.ui.theme.AppRefreshContainer
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import androidx.compose.foundation.background
import ru.lumastack.lumawork.ui.theme.appScreenBackground

private enum class ToolsSection(val title: String) { Pax("PAX"), P8("UniTodi P8"), Morefun("Morefun"), History("История") }

@Composable
fun ToolsRoute(owner: String, token: String, repository: FtpRepository,
    widthClass: AppWidthClass, onFtp: () -> Unit, onWiki: () -> Unit,
) {
    val context = LocalContext.current
    val transfers = repository.transfers
    if (transfers == null) {
        ToolCard("Файлы FTP недоступны") { Text("Локальное хранилище FTP не подключено."); TextButton(onClick = onFtp) { Text("Загрузить через FTP") } }
        return
    }
    val model: ToolsViewModel = viewModel(key = "tools-$owner", factory = ToolsViewModel.factory(context, repository, owner, token))
    val state by model.state.collectAsStateWithLifecycle()
    val mtk by model.mtk.state.collectAsStateWithLifecycle()
    val usb by model.usb.state.collectAsStateWithLifecycle()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var section by rememberSaveable(owner) { mutableStateOf(ToolsSection.Pax) }
    var importKind by rememberSaveable(owner) { mutableStateOf(PaxArchiveKind.Firmware) }
    var otherHistoryExpanded by rememberSaveable(owner) { mutableStateOf(false) }
    var pendingDelete by remember(owner) { mutableStateOf<FirmwareHistoryRecord?>(null) }
    val v10 by model.v10.state.collectAsStateWithLifecycle()
    val activeV10 = v10.progress?.takeIf { it.active }?.id
    val firmwareHistory = remember(state.snapshot.history, activeV10) {
        state.snapshot.firmwareHistory().filterNot { it.id == activeV10 }
    }
    val otherHistory = remember(state.snapshot.history) { state.snapshot.nonFirmwareHistory() }
    val historyZone = ZoneId.systemDefault()
    val today = LocalDate.now(historyZone)
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val importFirmware = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) model.importFirmware(uri, importKind)
    }
    val importMtkFirmware = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) model.importMtkFirmware(uri)
    }
    LaunchedEffect(token) { model.updateToken(token) }
    LaunchedEffect(model, lifecycle, section) {
        if (section == ToolsSection.P8) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            model.mtk.setVisible(true)
            try { kotlinx.coroutines.awaitCancellation() } finally { model.mtk.setVisible(false) }
        }
    }
    LaunchedEffect(model, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            model.usb.start(); model.usb.scan(); model.refresh()
            try {
                while (true) {
                    delay(2_000)
                    model.usb.scan()
                    if (model.state.value.files.any { it.downloading }) model.refresh(verifyHash = false)
                }
            } finally { model.usb.close() }
        }
    }
    // Entering this route again (including return from FTP) starts the lifecycle block above and revalidates the selection.
    LaunchedEffect(section) { if (section == ToolsSection.Pax) model.refresh() }
    LaunchedEffect(state.notice) { state.notice?.let { snackbar.showSnackbar(it); model.notice(null) } }
    ToolsHeaderSegments(ToolsSection.entries.map { it.title }, section.ordinal, { section = ToolsSection.entries[it] })
    ToolsTheme {
    Scaffold(modifier = Modifier.background(appScreenBackground()), containerColor = androidx.compose.ui.graphics.Color.Transparent, snackbarHost = { SnackbarHost(snackbar) }) { padding ->
        Box(Modifier.padding(padding).fillMaxSize(), contentAlignment = androidx.compose.ui.Alignment.TopCenter) {
            AppRefreshContainer(Modifier.widthIn(max = if (widthClass == AppWidthClass.Expanded) 1180.dp else 768.dp).fillMaxSize(), isRefreshing = state.loading, onRefresh = { model.usb.scan(); model.refresh() }) {
                LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = AppContentHorizontalPadding, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (state.snapshot.operation.phase != UpdatePhase.Idle && section != ToolsSection.Pax) item {
                        Text(state.snapshot.operation.phase.title, style = MaterialTheme.typography.labelLarge)
                    }
                    when (section) {
                        ToolsSection.Pax -> item {
                            PaxFirmwarePanel(state, usb,
                                onModel = model::selectPaxModel, onMode = model::selectInstallMode, onPinpadOs = model::setPinpadExpectedOs,
                                onImport = { kind -> importKind = kind; importFirmware.launch(arrayOf("application/x-7z-compressed", "application/zip", "application/rar", "application/vnd.rar", "application/x-rar-compressed", "application/x-rar", "application/octet-stream")) },
                                onFtp = model::openArchivePicker, onArchive = model::selectArchive, onCancelDownload = model::cancelArchiveDownload, onStart = model::startFirmware, onResume = model::resumeFirmware,
                                onRetryConnection = model::retryConnection, onReset = model::resetPaxFirmware,
                                connection = {
                                    ToolsDeviceWorkspace(usb, model.usb::scan, model.usb::requestPermission,
                                        model.usb::probe, model.usb::cancelProbe, onWiki,
                                        firmwareBusy = state.globalInstallBusy, paxModel = state.paxModel)
                                })
                        }
                        ToolsSection.P8 -> item {
                            MtkFirmwarePanel(mtk, state,
                                onArchive = { importMtkFirmware.launch(arrayOf("application/zip", "application/octet-stream")) },
                                onFtp = model::openMtkArchivePicker, onInspect = model.mtk::inspect,
                                onInspectAgent = model.mtk::inspectAgent,
                                onCancel = model.mtk::cancelInspection, onCancelDownload = model::cancelMtkDownload,
                                onDownload=model.mtk::download,onEmergency=model.mtk::emergencyStop,onBootConfirmed=model.mtk::confirmBoot,
                                onRecover = model.mtk::recoverFirmware,
                                onReset=model::resetMtkFirmware)
                        }
                        ToolsSection.Morefun -> item { V10Panel(model, state, usb, v10) }
                        ToolsSection.History -> {
                            val editing = !state.loading && !state.checking
                            if (firmwareHistory.isEmpty() && !state.loading) item { Text("История прошивок пуста.") }
                            firmwareHistory.groupHistoryByDay(historyZone) { it.historyTime }.forEach { (day, entries) ->
                                item(key = "firmware-day:$day") { ToolsHistoryDayHeader(day, today) }
                                items(entries, key = { "firmware:${it.id}" }) { entry ->
                                    FirmwareHistoryCard(entry, editing, onDelete = { pendingDelete = entry }, onShare = {
                                            scope.launch {
                                                try { shareFirmwareHistory(context, entry) }
                                                catch (cancelled: CancellationException) { throw cancelled }
                                                catch (_: Exception) { model.notice("Не удалось поделиться журналом прошивки.") }
                                            }
                                        })
                                }
                            }
                            if (otherHistory.isNotEmpty()) item {
                                OtherToolsHistoryHeader(otherHistoryExpanded) { otherHistoryExpanded = !otherHistoryExpanded }
                            }
                            if (otherHistoryExpanded) otherHistory.groupHistoryByDay(historyZone) { it.time }.forEach { (day, entries) ->
                                item(key = "event-day:$day") { ToolsHistoryDayHeader(day, today) }
                                items(entries, key = { "event:${it.id}" }) { event ->
                                    ToolCard(event.kind.title) {
                                        Text(toolDate(event.time), style = MaterialTheme.typography.labelMedium)
                                        SelectionContainer { Text(event.detail, style = MaterialTheme.typography.bodyMedium) }
                                        event.request?.let { Text("Заявка: ${it.number}", style = MaterialTheme.typography.bodySmall) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    } // Tools-only palette; shell and other app routes retain their own theme.
    if (state.v10ArchivePicker) {
        FirmwareArchivePicker(state, model::closeArchivePicker, model::navigateArchiveFtp,
            onDownload = { item -> model.closeArchivePicker(); model.v10.download(item) },
            onSaved = { id -> model.closeArchivePicker(); model.v10.saved(id) })
    }
    if (state.archivePicker != null) {
        FirmwareArchivePicker(state, model::closeArchivePicker, model::navigateArchiveFtp, model::downloadArchive,
            onSaved = { id -> val kind = state.archivePicker!!; model.closeArchivePicker(); model.prepareFirmwareFromFtp(id, kind) })
    }
    if (state.mtkArchivePicker) MtkArchivePicker(state, model::closeArchivePicker,
        onRefresh = { model.navigateArchiveFtp(MTK_P8_FTP_PATH) }, onDownload = model::downloadMtkArchive,
        onSaved = { id -> model.closeArchivePicker(); model.prepareMtkFromFtp(id) })
    pendingDelete?.let { entry ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("Удалить запись о прошивке?") },
            text = { Text("${entry.model} · ${entry.displayDate}") },
            dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text("Отмена") } },
            confirmButton = {
                TextButton(onClick = { if (model.deleteFirmwareHistory(entry.id)) pendingDelete = null }, enabled = !state.loading && !state.checking,
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("Удалить") }
            },
        )
    }
    v10.progress?.takeIf { it.awaitingConfirmation }?.let { result ->
        if (result.stage == V10Stage.Boot) {
            V10ReconnectDialog(result.id) { V10FirmwareService.acknowledge(result) }
            return@let
        }
        if (result.stage == V10Stage.Vos) {
            V10OsInstalledDialog { V10FirmwareService.acknowledge(result) }
            return@let
        }
        val duration = if (v10.durations.size == V10Stage.entries.size) {
            " Время записи файлов — ${v10.durations.values.sum() / 1000} с."
        } else ""
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Прошивка завершена") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    V10ScreenImage(R.drawable.v10_reconnecting, "Переподключение 1/5. Пожалуйста подождите")
                    Text("Все три файла записаны.${result.app?.let { " Версия APP ${it.version}." }.orEmpty()}$duration")
                    Text("«Переподключение 1/5» — штатное ожидание подключения к терминалу. Повторная прошивка не требуется.")
                    Text("Подключите V10 к выключенному MoreFun и включите терминал.")
                }
            },
            confirmButton = { TextButton(onClick = { V10FirmwareService.acknowledge(result) }) { Text("Готово") } },
        )
    }
    if (state.installation.awaitingCompletionAcknowledgement) {
        val completed = state.installation
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Операция завершена успешно") },
            text = { Text(when {
                completed.model == PaxModel.S210 && completed.mode != PaxInstallMode.Prolin ->
                    "Прошивка PAX S210 записана. Нажмите красную Cancel на пинпаде и дождитесь загрузки. После этого USB-кабель можно отключить."
                completed.model == PaxModel.S210 ->
                    "OS PAX S210 записана и проверена. USB-кабель можно отключить. Для загрузки приложения выберите APP."
                completed.mode == PaxInstallMode.RemoveMainApp ->
                    "MAINAPP удалён. USB-кабель можно отключить."
                else -> "${completed.model.title}: операция завершена, результат проверен. USB-кабель можно отключить."
            }) },
            confirmButton = { TextButton(onClick = model::acknowledgeFirmwareCompletion) { Text("ОК") } },
        )
    }
    state.inspected?.let { file ->
        val selected = state.snapshot.selection?.takeIf { it.file.id == file.id }
        val available = state.files.any { it.id == file.id && !it.downloading }
        AppFormDialog(title = file.name, onDismiss = model::closeFile,
            confirmLabel = if (selected == null) "Выбрать и проверить" else "Проверить повторно",
            onConfirm = { if (selected == null) model.choose(file.id) else model.check(file.id) },
            isBusy = state.checking, confirmEnabled = !state.loading && available) {
                item { FileDetails(file, selected?.sha256) }
                if (!available) item {
                    Text("Файл отсутствует или недоступен. Выберите другой файл или загрузите его через FTP.", color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = { model.closeFile(); onFtp() }) { Text("Загрузить файл через FTP") }
                }
                item { Text(state.checkMessage ?: "Выбор сохраняет файл и SHA-256. Для записи подготовьте ZIP, RAR или 7z под выбранную модель PAX.") }
                if (file.name.equals("update.zip", true)) item { Text("Имя update.zip не подтверждает совместимость с выбранной моделью PAX.", style = MaterialTheme.typography.bodyMedium) }
                if (state.checking) item { LinearProgressIndicator(Modifier.fillMaxWidth()); Text("Проверка файла и SHA-256…") }
                if (available && file.name.isPaxArchiveName()) item {
                    TextButton(onClick = { model.prepareFirmwareFromFtp(file.id) }, enabled = !state.firmwareBusy && !state.globalInstallBusy) { Text("Подготовить архив для ${state.paxModel.title}") }
                }
                if (selected != null) item { TextButton(onClick = { model.clearSelection() }, enabled = !state.checking) { Text("Сбросить сохранённый выбор") } }
        }
    }
}

@Composable internal fun ToolCard(title: String, content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = androidx.compose.foundation.shape.RoundedCornerShape(20.dp),
        color = ToolsColors.current.card, contentColor = ToolsColors.current.ink) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium); content()
        }
    }
}
@Composable private fun FileDetails(file: LocalToolFile, hash: String?) {
    SelectionContainer { Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Размер: ${android.text.format.Formatter.formatFileSize(LocalContext.current, file.size)} · загрузка: ${toolDate(file.downloadedAt)}", style = MaterialTheme.typography.bodySmall)
        Text("SHA-256: ${hash ?: "будет рассчитан при выборе"}", style = MaterialTheme.typography.bodySmall)
    } }
}
internal fun toolDate(time: Long): String = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm").withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(time))
