package ru.lumastack.lumawork.data.tools

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import ru.lumastack.lumawork.BuildConfig
import ru.lumastack.lumawork.R

internal class V10Journal(context: Context, val owner: String, val mode: String) {
    val id = UUID.randomUUID().toString()
    private val history = FirmwareHistoryStore(FileToolsStore(context))
    private val start = System.currentTimeMillis()
    private val elapsed = SystemClock.elapsedRealtime()
    val durationMs get() = SystemClock.elapsedRealtime() - elapsed
    private var log = listOf(FirmwareLogEntry(start,
        "V10 · ${BuildConfig.VERSION_NAME} · ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE}"))

    fun add(message: String) {
        log = log.appendFirmwareLog(System.currentTimeMillis(), "+$durationMs мс · $message", 512)
    }

    suspend fun save(kind: ToolsEventKind, detail: String) {
        val now = System.currentTimeMillis()
        val info = FirmwareHistoryInfo("UniTodi V10", mode, start, log.appendFirmwareLog(now, detail, 512))
        history.recordV10(owner, ToolsEvent(id, now, kind, detail, firmware = info))
    }
}

internal data class V10Progress(
    val owner: String, val id: String, val stage: V10Stage, val key: String,
    val message: String, val percent: Int? = null, val active: Boolean = true,
    val written: Boolean = false, val historyError: Boolean = false, val failedBeforeWrite: Boolean = false,
    val acknowledged: Boolean = false, val durationMs: Long = 0, val app: V10App? = null,
) {
    val complete get() = stage == V10Stage.App && written && !active
    val awaitingConfirmation get() = written && !active && !acknowledged && (stage == V10Stage.Boot || stage == V10Stage.App)
    val status get() = percent?.let { "$message · $it%" } ?: message
}

private data class V10Request(val journal: V10Journal, val blocks: List<ByteArray>, val initial: V10Progress)

class V10FirmwareService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var running = false

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val request = pending
        if (running) return START_NOT_STICKY
        if (request == null || intent?.getStringExtra("id") != request.journal.id) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        pending = null
        running = true
        val foreground = runCatching {
            val channel = "v10-firmware"
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(channel, "Прошивка UniTodi V10", NotificationManager.IMPORTANCE_LOW))
            val notification = Notification.Builder(this, channel).setSmallIcon(R.drawable.ic_nav_folder_open)
                .setContentTitle("UniTodi V10 · ${request.journal.mode}")
                .setContentText("Идёт запись. Не отключайте USB.").setOngoing(true).build()
            if (Build.VERSION.SDK_INT >= 29) startForeground(10410, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            else startForeground(10410, notification)
        }
        scope.launch {
            try {
                execute(request, foreground)
            } finally {
                withContext(Dispatchers.Main.immediate + NonCancellable) {
                    running = false
                    stopSelf(startId)
                    terminalOperationGate.release(request.journal.id)
                }
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun execute(request: V10Request, foreground: Result<Unit>) {
        val (journal, blocks, initial) = request
        val manager = getSystemService(UsbManager::class.java)
        var progress = initial
        var writing = false
        val wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LumaWork:V10")
        try {
            foreground.getOrThrow()
            wake.acquire(200_000)
            journal.add("${requireNotNull(initial.app).file(initial.stage)} · USB 0103:6061")
            journal.save(ToolsEventKind.Interrupted, "Связь со службой прервана до подтверждения этапа.")
            withTimeout(180_000) {
                V10Usb.open(manager, initial.key, journal::add).use { usb ->
                    journal.add("USB-доступ разрешён · CDC 38400 → 115200 8N1 · OUT 01 · IN 81")
                    var lastCheckpoint = -1
                    try {
                        val session = V10Session(usb, onProgress = { message, percent, detail ->
                            ensureActive()
                            journal.add(detail)
                            progress = progress.copy(message = message, percent = percent)
                            mutable.value = progress
                            if (percent != null && percent / 20 > lastCheckpoint) {
                                lastCheckpoint = percent / 20
                                writing = true
                                // Never interrupt a device write just because the journal cannot be updated.
                                try {
                                    journal.save(ToolsEventKind.Interrupted, "Запись прервана. Результат этапа не подтверждён.")
                                } catch (failure: Exception) {
                                    if (failure is CancellationException) throw failure
                                    journal.add("Ошибка сохранения журнала: ${failure.javaClass.simpleName}")
                                }
                            }
                        }, trace = journal::add)
                        session.install(initial.stage, blocks)
                    } finally {
                        journal.add("USB OUT ${usb.sent} байт · IN ${usb.received} байт · ZLP ${usb.zeroPackets} · " +
                            "ошибки/тайм-ауты чтения ${usb.readFailures} · подключение: ${manager.deviceList.containsKey(initial.key)}")
                    }
                }
            }
            val duration = journal.durationMs
            progress = progress.copy(written = true, percent = 100, durationMs = duration,
                message = "Файл записан за ${duration / 1000} с. Пинпад подтвердил запись.")
        } catch (error: Exception) {
            journal.add("${error.javaClass.simpleName} · ${progress.status}")
            val reason = if (error is CancellationException) "Сеанс прерван или истекло время ожидания."
                else error.message ?: "Ошибка USB."
            journal.add(if (writing) "Начато выполнение этапа, итог записи не подтверждён."
                else "Стирание и передача файла не начинались.")
            progress = progress.copy(message = reason, percent = null, failedBeforeWrite = !writing)
        } finally {
            if (wake.isHeld) wake.release()
            val kind = when {
                progress.written -> ToolsEventKind.InstallationWritten
                writing -> ToolsEventKind.InstallationUnknown
                else -> ToolsEventKind.Diagnostic
            }
            withContext(NonCancellable) {
                val saved = runCatching { journal.save(kind, progress.message) }
                mutable.value = progress.copy(active = false, historyError = saved.isFailure)
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        internal fun acknowledge(result: V10Progress) {
            if (result.awaitingConfirmation) mutable.compareAndSet(result, result.copy(acknowledged = true))
        }

        internal fun clearResult(owner: String) {
            val result = mutable.value ?: return
            if (result.owner == owner && !result.active) mutable.compareAndSet(result, null)
        }

        private var pending: V10Request? = null
        private val mutable = MutableStateFlow<V10Progress?>(null)
        internal val state = mutable.asStateFlow()

        internal suspend fun start(context: Context, owner: String, stage: V10Stage, key: String, firmware: V10Firmware, observedMs: Long?) {
            val journal = V10Journal(context, owner, firmware.app.title(stage))
            journal.add("Этап ${stage.ordinal + 1}/3 · комплект V10 ${firmware.app.version} · ${firmware.app.size(stage)} байт")
            observedMs?.let { journal.add("С момента обнаружения V10 приложением прошло $it мс") }
            check(terminalOperationGate.tryAcquire(journal.id)) { "USB занят другой операцией." }
            val initial = V10Progress(owner, journal.id, stage, key, "Открытие USB", app = firmware.app)
            pending = V10Request(journal, firmware[stage], initial)
            mutable.value = initial
            try {
                context.startForegroundService(Intent(context, V10FirmwareService::class.java).putExtra("id", journal.id))
                    ?: error("Не удалось запустить службу V10.")
            } catch (error: Exception) {
                pending = null
                terminalOperationGate.release(journal.id)
                val reason = error.message ?: "Ошибка запуска службы V10."
                val saved = runCatching { journal.save(ToolsEventKind.Diagnostic, reason) }
                mutable.value = initial.copy(active = false, message = reason, historyError = saved.isFailure)
            }
        }
    }
}
