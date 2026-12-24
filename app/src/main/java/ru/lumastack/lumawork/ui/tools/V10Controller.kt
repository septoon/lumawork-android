package ru.lumastack.lumawork.ui.tools

import android.content.Context
import android.net.Uri
import java.io.InputStream
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import ru.lumastack.lumawork.data.ftp.*
import ru.lumastack.lumawork.data.tools.*

internal data class V10UiState(
    val ready: Boolean = false,
    val loading: Boolean = false,
    val message: String? = null,
    val download: FtpTransfer? = null,
    val stage: V10Stage = V10Stage.Boot,
    val previousKey: String? = null,
    val progress: V10Progress? = null,
)

internal class V10Controller(
    private val context: Context, private val owner: String, ftp: FtpRepository,
    private val token: () -> String, private val scope: CoroutineScope, private val usb: UsbToolsMonitor,
    private val refresh: () -> Unit,
) {
    private val transfers = requireNotNull(ftp.transfers)
    private val mutable = MutableStateFlow(V10UiState())
    val state = mutable.asStateFlow()
    private var firmware: V10Firmware? = null

    init {
        scope.launch {
            V10FirmwareService.state.filterNotNull().filter { it.owner == owner }.collect { progress ->
                val next = if (progress.written) V10Stage.entries.getOrNull(progress.stage.ordinal + 1) else null
                mutable.update {
                    it.copy(progress = progress, stage = next ?: progress.stage, message = null,
                        previousKey = if (next != null) progress.key else it.previousKey)
                }
                if (!progress.active) {
                    usb.scan()
                    refresh()
                }
            }
        }
    }

    fun download(item: FtpItem) = prepare("FTP · $V10_ZIP") {
        require(!item.isDirectory && item.name.equals(V10_ZIP, true) && normalizeFtpPath(item.path) == "$V10_FTP/${item.name}") {
            "Выберите $V10_ZIP в папке «ПО для V10»."
        }
        var record = transfers.start(owner, token(), item, FtpTransferAction.Download)
        while (record.state.isActive) {
            mutable.update { it.copy(download = record) }
            delay(1000)
            record = transfers.refresh(owner).firstOrNull { it.id == record.id } ?: error("Загрузка V10 не найдена.")
        }
        check(record.state == FtpTransferState.Completed) { record.errorMessage ?: "Загрузка V10 отменена." }
        open(record.id)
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

    private suspend fun open(id: String) = requireNotNull(transfers.savedFile(owner, id)) {
        "Скачанный ZIP недоступен."
    }.inputStream()

    fun saved(id: String) = prepare("Сохранённый $V10_ZIP") { open(id) }
    fun importZip(uri: Uri) = prepare("Локальный ZIP V10") {
        requireNotNull(context.contentResolver.openInputStream(uri)) { "Не удалось открыть ZIP." }
    }

    private fun prepare(source: String, input: suspend () -> InputStream) {
        if (state.value.loading || state.value.progress?.active == true || firmware != null) return
        mutable.update { it.copy(loading = true, message = source) }
        scope.launch(Dispatchers.IO) {
            val journal = V10Journal(context, owner, "Подготовка комплекта")
            journal.add(source)
            try {
                val pkg = input().use { stream ->
                    mutable.update { it.copy(download = null, message = "Распаковка и проверка ZIP") }
                    V10Firmware.unpack(stream) { line ->
                        journal.add(line)
                        mutable.update { it.copy(message = line) }
                    }
                }
                withContext(Dispatchers.Main) {
                    firmware = pkg
                    mutable.update { it.copy(ready = true, message = null) }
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
            val journal = V10Journal(context, owner, stage.title)
            journal.add("USB 0103:6061 · запрос разрешения Android")
            val reason = result.error ?: "V10 отключён до получения доступа USB."
            runCatching { journal.save(ToolsEventKind.Diagnostic, reason) }
                .onFailure { mutable.update { it.copy(message = "Не удалось сохранить отказ USB в истории.") } }
            refresh()
        }
    }

    fun continueAfter(stage: V10Stage) {
        val next = V10Stage.entries.getOrNull(stage.ordinal + 1) ?: return
        if (state.value.ready && state.value.progress == null) mutable.update { it.copy(stage = next) }
    }

    fun start(stage: V10Stage, key: String) {
        val pkg = firmware ?: return
        val current = state.value
        if (current.stage != stage || current.progress?.active == true || current.previousKey == key) return
        scope.launch {
            try {
                V10FirmwareService.start(context, owner, stage, key, pkg)
            } catch (error: IllegalStateException) {
                mutable.update { it.copy(message = error.message) }
            }
        }
    }

    fun reset() {
        if (state.value.loading || state.value.progress?.active == true) return
        V10FirmwareService.clearResult(owner)
        firmware = null
        mutable.value = V10UiState()
    }
}
