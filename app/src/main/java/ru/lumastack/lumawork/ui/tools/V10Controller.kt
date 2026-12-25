package ru.lumastack.lumawork.ui.tools

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.provider.OpenableColumns
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import ru.lumastack.lumawork.data.ftp.*
import ru.lumastack.lumawork.data.tools.*

internal data class V10UiState(
    val library: V10Library = V10Library(),
    val app: V10App? = null,
    val loading: Boolean = false,
    val message: String? = null,
    val download: FtpTransfer? = null,
    val stage: V10Stage = V10Stage.Boot,
    val previousKey: String? = null,
    val progress: V10Progress? = null,
    val durations: Map<V10Stage, Long> = emptyMap(),
) {
    val ready get() = app != null && library.verified(app)
    val canChange get() = !loading && progress?.active != true && (stage == V10Stage.Boot || progress?.complete == true)
    val image get() = progress?.app ?: app
    fun title(stage: V10Stage) = image?.title(stage) ?: stage.title
    fun file(stage: V10Stage) = image?.file(stage) ?: stage.file
    fun size(stage: V10Stage) = image?.size(stage) ?: stage.size
}

internal class V10Controller(
    private val context: Context, private val owner: String, ftp: FtpRepository,
    private val token: () -> String, private val scope: CoroutineScope, private val usb: UsbToolsMonitor,
    private val refresh: () -> Unit,
) {
    private val transfers = requireNotNull(ftp.transfers)
    private val mutable = MutableStateFlow(V10UiState())
    val state = mutable.asStateFlow()
    private val library = V10FirmwareLibrary(File(context.noBackupFilesDir, "v10-firmware/${mtkSha256(owner.toByteArray())}"))
    private var restored = false
    private var firmware: V10Firmware? = null

    private var observedUsb: Pair<String, Long>? = null

    init {
        scope.launch {
            usb.state.map { devices -> devices.devices.singleOrNull { it.isV10Candidate() }?.key }
                .distinctUntilChanged().collect { key ->
                    observedUsb = key?.let { it to SystemClock.elapsedRealtime() }
                }
        }
        scope.launch {
            V10FirmwareService.state.filterNotNull().filter { it.owner == owner }.collect { progress ->
                val next = if (progress.written) V10Stage.entries.getOrNull(progress.stage.ordinal + 1) else null
                mutable.update {
                    it.copy(progress = progress, stage = next ?: progress.stage, message = null,
                        durations = if (progress.written) it.durations + (progress.stage to progress.durationMs) else it.durations,
                        previousKey = when (next) {
                            V10Stage.Vos -> progress.key
                            V10Stage.App -> null
                            else -> it.previousKey
                        })
                }
                if (!progress.active) {
                    usb.scan()
                    refresh()
                }
            }
        }
    }

    fun restore() {
        if (restored) return
        restored = true
        prepare("Восстановление комплекта V10", restoring = true) { report ->
            val saved = library.read()
            mutable.update { it.copy(library = saved) }
            saved.current?.let { library.select(it.id, report) }
        }
    }

    fun select(id: String) = prepare("Выбор сохранённого комплекта") { report ->
        library.select(id, report)
    }

    fun download(item: FtpItem) = prepare("FTP · ${item.name}") { report ->
        require(!item.isDirectory && item.name.endsWith(".zip", true) && normalizeFtpPath(item.path).startsWith("$V10_FTP/")) {
            "Выберите ZIP в папке «ПО для V10»."
        }
        var record = transfers.start(owner, token(), item, FtpTransferAction.Download)
        while (record.state.isActive) {
            mutable.update { it.copy(download = record) }
            delay(1000)
            record = transfers.refresh(owner).firstOrNull { it.id == record.id } ?: error("Загрузка V10 не найдена.")
        }
        check(record.state == FtpTransferState.Completed) { record.errorMessage ?: "Загрузка V10 отменена." }
        importDownload(record, report)
    }

    fun cancelDownload() {
        val id = state.value.download?.id ?: return
        scope.launch {
            try {
                transfers.cancel(owner, id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                mutable.update { it.copy(message = "Не удалось отменить загрузку. Проверьте состояние FTP.") }
            }
        }
    }

    private suspend fun importDownload(record: FtpTransfer, report: (String) -> Unit): Pair<V10Library, V10Firmware> {
        val path = normalizeFtpPath(record.remotePath)
        require(!record.folderArchive && path.startsWith("$V10_FTP/") && path.endsWith(".zip", true)) {
            "Выберите ZIP из каталога V10."
        }
        val file = requireNotNull(transfers.savedFile(owner, record.id)) { "Скачанный ZIP недоступен." }
        mutable.update { it.copy(download = null) }
        report("Распаковка и проверка ${record.fileName}")
        return file.inputStream().use { library.importZip(it, record.fileName, path, report) }
    }

    fun saved(id: String) = prepare("Скачанный комплект V10") { report ->
        val record = requireNotNull(transfers.records(owner).find { it.id == id }) { "Загрузка не найдена." }
        importDownload(record, report)
    }

    fun importZip(uri: Uri) = prepare("Локальный ZIP V10") { report ->
        val resolver = context.contentResolver
        val name = runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        }.getOrNull() ?: "Архив из файла"
        report("Распаковка и проверка $name")
        requireNotNull(resolver.openInputStream(uri)) { "Не удалось открыть ZIP." }.use {
            library.importZip(it, name, null, report)
        }
    }

    private fun prepare(source: String, restoring: Boolean = false,
        load: suspend ((String) -> Unit) -> Pair<V10Library, V10Firmware>?,
    ) {
        if (!restoring && !state.value.canChange) return
        mutable.update { it.copy(loading = true, message = source) }
        scope.launch(Dispatchers.IO) {
            val journal = V10Journal(context, owner, "Подготовка комплекта")
            journal.add(source)
            try {
                val result = load { line ->
                    journal.add(line)
                    mutable.update { it.copy(message = line) }
                }
                withContext(Dispatchers.Main) {
                    if (!restoring) V10FirmwareService.clearResult(owner)
                    firmware = result?.second
                    mutable.update {
                        val base = if (restoring) it else V10UiState(loading = true)
                        base.copy(library = result?.first ?: it.library, app = firmware?.app, message = null)
                    }
                }
            } catch (failure: Exception) {
                val reason = if (failure is CancellationException) "Подготовка прервана." else failure.message ?: "Ошибка ZIP."
                journal.add(failure.javaClass.simpleName)
                val saved = withContext(NonCancellable) { runCatching { journal.save(ToolsEventKind.Diagnostic, reason) } }
                mutable.update { it.copy(message = if (saved.isSuccess) reason else "$reason Журнал недоступен.") }
            } finally {
                mutable.update { it.copy(loading = false, download = null) }
                withContext(Dispatchers.Main) { refresh() }
            }
        }
    }

    fun requestPermission(key: String) {
        val stage = state.value.stage
        if (usb.state.value.permissionPending != null) return
        usb.requestPermission(key)
        scope.launch {
            val result = usb.state.first { it.permissionPending != key }
            // The permission broadcast clears pending before the monitor refreshes device flags.
            if (result.error == null && result.devices.any { it.key == key }) return@launch
            val journal = V10Journal(context, owner, state.value.title(stage))
            journal.add("USB 0103:6061 · запрос разрешения Android")
            val reason = result.error ?: "V10 отключён до получения доступа USB."
            runCatching { journal.save(ToolsEventKind.Diagnostic, reason) }
                .onFailure { mutable.update { it.copy(message = "Не удалось сохранить отказ USB в истории.") } }
            refresh()
        }
    }

    fun continueAfter(stage: V10Stage) {
        val next = V10Stage.entries.getOrNull(stage.ordinal + 1) ?: return
        if (state.value.ready && state.value.canChange && state.value.progress == null) mutable.update { it.copy(stage = next) }
    }

    fun start(stage: V10Stage, key: String) {
        val pkg = firmware ?: return
        val current = state.value
        if (!current.ready || current.loading || current.stage != stage || current.progress?.active == true ||
            current.progress?.awaitingConfirmation == true || current.previousKey == key) return
        scope.launch {
            try {
                val observedMs = observedUsb?.takeIf { it.first == key }?.let { SystemClock.elapsedRealtime() - it.second }
                V10FirmwareService.start(context, owner, stage, key, pkg, observedMs)
            } catch (error: IllegalStateException) {
                mutable.update { it.copy(message = error.message) }
            }
        }
    }

    fun reset() {
        if (state.value.loading || state.value.progress?.active == true) return
        V10FirmwareService.clearResult(owner)
        mutable.update { V10UiState(library = it.library, app = it.app) }
    }
}
