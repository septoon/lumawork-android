package ru.lumastack.lumawork.ui.network

import android.app.Application
import android.net.Uri
import android.os.SystemClock
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.lumastack.lumawork.data.network.CABLE_FILE_LIMIT
import ru.lumastack.lumawork.data.network.CABLE_MAX_FILES
import ru.lumastack.lumawork.data.network.CABLE_SELECTION_LIMIT
import ru.lumastack.lumawork.data.network.CableEndpoint
import ru.lumastack.lumawork.data.network.CableFile
import ru.lumastack.lumawork.data.network.CableHttp
import ru.lumastack.lumawork.data.network.CableMode
import ru.lumastack.lumawork.data.network.CableSession
import ru.lumastack.lumawork.data.network.CableSessionState
import ru.lumastack.lumawork.data.network.CableSocket
import ru.lumastack.lumawork.data.network.canUseCable
import ru.lumastack.lumawork.data.network.copyCableBytes
import ru.lumastack.lumawork.data.network.safeCableFileName

internal data class CableUiState(
    val files: List<CableFile> = emptyList(),
    val incoming: CableFile? = null,
    val preparing: Boolean = false,
    val running: Boolean = false,
    val address: String? = null,
    val code: String? = null,
    val seconds: Long = 0,
    val session: CableSessionState = CableSessionState(),
    val notice: String? = null,
)

internal class CableTransferModel(private val app: Application) : AndroidViewModel(app) {
    private val stateLock = Any()
    private val resolver = app.contentResolver
    private val directory = File(app.cacheDir, "cable-files")
    private val mutable = MutableStateFlow(CableUiState())
    val state = mutable.asStateFlow()
    private var active: Active? = null
    private var preparing: Job? = null
    private var saving: Job? = null

    private class Active(val socket: CableSocket, val session: CableSession) {
        var server: Job? = null
        var status: Job? = null
    }

    init { runCatching { directory.listFiles()?.forEach { it.delete() } } }

    fun prepare(uris: List<Uri>) {
        if (uris.isEmpty() || active != null || preparing?.isActive == true) return
        if (uris.size > CABLE_MAX_FILES) {
            mutable.update { it.copy(notice = "Можно выбрать до $CABLE_MAX_FILES файлов.") }
            return
        }
        mutable.update { it.copy(preparing = true, notice = null) }
        preparing = viewModelScope.launch {
            val staged = mutableListOf<CableFile>()
            val paths = mutableListOf<File>()
            var retained = false
            try {
                withContext(Dispatchers.IO) {
                    check(directory.isDirectory || directory.mkdirs())
                    var remaining = CABLE_SELECTION_LIMIT
                    for (uri in uris.distinct()) {
                        if (uri.scheme != "content") throw IOException("Unsupported document")
                        val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                            if (cursor.moveToFirst()) cursor.getString(0) else null
                        }
                        val path = File.createTempFile("selection-", ".part", directory)
                        paths.add(path)
                        val size = resolver.openInputStream(uri)?.use { input ->
                            path.outputStream().buffered().use { output ->
                                copyCableBytes(input, output, null, minOf(remaining, CABLE_FILE_LIMIT)) { isActive }
                            }
                        } ?: throw IOException("Cannot open source")
                        remaining -= size
                        staged += CableFile(UUID.randomUUID().toString(), safeCableFileName(name.orEmpty()), path, size)
                    }
                }
                val old = mutable.value.files
                mutable.update { it.copy(files = staged.toList(), preparing = false) }
                retained = true
                old.forEach { it.file.delete() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                mutable.update { it.copy(notice = "Не удалось прочитать файлы. Лимит — 32 МБ на файл и 64 МБ на выбор.") }
            } finally {
                if (!retained) paths.forEach(File::delete)
                mutable.update { it.copy(preparing = false) }
            }
        }
    }

    fun start(mode: CableMode, endpoint: CableEndpoint): Unit = synchronized(stateLock) {
        if (active != null || mutable.value.preparing || mutable.value.incoming != null) return
        if (!app.canUseCable()) {
            mutable.update { it.copy(notice = "Локальный доступ недоступен в этой версии Android.") }
            return
        }
        if (!directory.isDirectory && !directory.mkdirs()) {
            mutable.update { it.copy(notice = "Не удалось подготовить место для файлов.") }
            return
        }
        val socket = CableSocket(app, endpoint)
        val session = CableSession(mode, endpoint, mutable.value.files, SystemClock::elapsedRealtime)
        val run = Active(socket, session)
        active = run
        mutable.update { it.copy(running = true, notice = null) }
        run.server = viewModelScope.launch(Dispatchers.IO) {
            var notice = "Сеанс завершён."
            try {
                val host = "${endpoint.address.hostAddress}:${socket.open()}"
                synchronized(stateLock) {
                    if (active === run) mutable.update {
                        it.copy(address = "http://$host", code = session.pairingCode(), seconds = remainingSeconds(session))
                    }
                }
                val http = CableHttp(session, host, directory) { file ->
                    synchronized(stateLock) {
                        if (active !== run || !session.alive() || mutable.value.incoming != null) false
                        else {
                            mutable.update { it.copy(incoming = file) }
                            true
                        }
                    }
                }
                socket.serve(session) { fd, client ->
                    http.handle(FileInputStream(fd), FileOutputStream(fd), client)
                }
                notice = if (session.alive()) "Соединение по кабелю прервалось." else "Действие кода или сеанса закончилось."
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                notice = if (mutable.value.address == null) "Недоступно: Android не подтвердил привязку к Ethernet."
                    else "Соединение по кабелю прервалось."
            } finally {
                finish(run, notice)
            }
        }
        run.status = viewModelScope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(500)
                if (!session.alive()) {
                    finish(run, "Действие кода или сеанса закончилось.")
                    break
                }
                synchronized(stateLock) {
                    if (active === run) mutable.update {
                        it.copy(code = session.pairingCode(), seconds = remainingSeconds(session), session = session.state.value)
                    }
                }
                if (mutable.value.address != null && !socket.pathIsPresent()) {
                    finish(run, "Соединение по кабелю прервалось.")
                    break
                }
            }
        }
    }

    fun decide(id: String, approve: Boolean) = synchronized(stateLock) {
        active?.let { run ->
            if (run.session.decide(id, approve)) mutable.update { it.copy(session = run.session.state.value) }
        }
    }

    fun stop(notice: String = "Сеанс остановлен.") {
        synchronized(stateLock) { active }?.let { finish(it, notice) }
    }

    private fun finish(run: Active, notice: String) {
        synchronized(stateLock) {
            if (active !== run) return
            active = null
            run.session.stop()
            run.socket.close()
            run.server?.cancel()
            run.status?.cancel()
            mutable.update { it.copy(running = false, address = null, code = null, seconds = 0, session = CableSessionState(), notice = notice) }
        }
    }

    private fun remainingSeconds(session: CableSession) =
        ((session.expiresAt - SystemClock.elapsedRealtime()).coerceAtLeast(0) + 999) / 1000

    fun save(uri: Uri?) {
        if (uri == null || saving?.isActive == true) return
        val file = mutable.value.incoming ?: return
        saving = viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val output = resolver.openOutputStream(uri, "w") ?: throw IOException("Cannot open destination")
                    output.use { out -> file.file.inputStream().use { input -> copyCableBytes(input, out, file.size, CABLE_FILE_LIMIT) } }
                }
                discard()
                mutable.update { it.copy(notice = "Файл сохранён.") }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                mutable.update { it.copy(notice = "Не удалось сохранить файл. Можно попробовать ещё раз.") }
            }
        }
    }

    fun discard() {
        synchronized(stateLock) {
            mutable.value.incoming?.file?.delete()
            mutable.update { it.copy(incoming = null) }
        }
    }

    fun leave() {
        stop()
        preparing?.cancel()
        saving?.cancel()
        discard()
        mutable.value.files.forEach { it.file.delete() }
        mutable.value = CableUiState()
    }

    override fun onCleared() {
        leave()
        super.onCleared()
    }
}
