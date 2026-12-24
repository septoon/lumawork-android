package ru.lumastack.lumawork.data.tools

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.hardware.usb.UsbManager
import android.os.*
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import ru.lumastack.lumawork.MainActivity
import ru.lumastack.lumawork.R

internal data class MtkFirmwareRequest(val initial: MtkInstallState, val pkg: MtkFirmwarePackage, val device: String,
    val deviceId: Int, val recovery: Boolean)
internal object MtkFirmwareRuntime {
    val mutable=MutableStateFlow<MtkInstallState?>(null)
    val state=mutable.asStateFlow()
    @Volatile var request: MtkFirmwareRequest?=null
}

/** Started from the visible waiting screen after USB permission. Never restarts or resumes commands. */
class MtkFirmwareService : Service() {
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private val link=AtomicReference<MtkWire?>()
    private val trace = MtkUsbDiagnostics()
    private val usbEvents = ArrayDeque<FirmwareLogEntry>()
    private val epoch=AtomicLong()
    private var job: Job?=null
    private val stopped=CompletableDeferred<Unit>()
    private var wake: PowerManager.WakeLock?=null
    private var snapshot=MtkInstallState()
    private lateinit var store: MtkFirmwareStore
    private var lastPersist=0L
    private var registered=false
    private val manager get()=getSystemService(USB_SERVICE) as UsbManager
    private val notifications get()=getSystemService(NotificationManager::class.java)
    private val receiver=object : BroadcastReceiver() {
        override fun onReceive(context: Context,intent: Intent) {
            val device = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, android.hardware.usb.UsbDevice::class.java)
            val event = if (intent.action == UsbManager.ACTION_USB_DEVICE_DETACHED) "DETACH" else "ATTACH"
            val id = device?.let { "%04X:%04X id=%d".format(it.vendorId, it.productId, it.deviceId) }
            synchronized(usbEvents) {
                if (usbEvents.size == 12) usbEvents.removeFirst()
                usbEvents.addLast(FirmwareLogEntry(System.currentTimeMillis(), "USB $event $id, t=${SystemClock.elapsedRealtime()} мс"))
            }
            epoch.incrementAndGet()
            if(intent.action==UsbManager.ACTION_USB_DEVICE_DETACHED) runCatching { link.getAndSet(null)?.close() }
        }
    }
    override fun onCreate() {
        super.onCreate();synchronized(Companion) { instance=this }
        notifications.createNotificationChannel(NotificationChannel(CHANNEL,"Прошивка UniTodi P8",NotificationManager.IMPORTANCE_LOW))
        ContextCompat.registerReceiver(this,receiver,IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        },ContextCompat.RECEIVER_NOT_EXPORTED)
        registered=true
    }
    override fun onBind(intent: Intent?): IBinder?=null
    override fun onStartCommand(intent: Intent?,flags: Int,startId: Int): Int {
        if(job?.isActive==true) return START_NOT_STICKY
        val request=MtkFirmwareRuntime.request
        if(request==null || intent?.getStringExtra("operation")!=request.initial.operationId ||
            terminalOperationGate.owner.value!=request.initial.operationId) {
            stopSelf();return START_NOT_STICKY
        }
        snapshot=request.initial;store=MtkFirmwareStore(this,snapshot.owner)
        if (MtkFirmwareRuntime.state.value?.active != true) {
            snapshot = snapshot.copy(phase = MtkInstallPhase.Interrupted)
            stopSelf()
            return START_NOT_STICKY
        }
        if (stopRequested == snapshot.operationId) {
            terminal(CancellationException("Операция остановлена до запуска USB-службы."))
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            if(Build.VERSION.SDK_INT>=29) startForeground(NOTIFICATION,notification(),ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            else startForeground(NOTIFICATION,notification())
        } catch (failure: Exception) {
            terminal(failure)
            job = scope.launch {
                try { archiveOutcome() } finally { stopSelf() }
            }
            return START_NOT_STICKY
        }
        job=scope.launch {
            try {
                wake=(getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"LumaWork:UniTodiP8").apply { acquire(30*60_000L) }
                withTimeout(25*60_000L) {
                    val openedEpoch=epoch.get()
                    val runContext=currentCoroutineContext()
                    val checkpoint={ runContext.ensureActive();check(epoch.get()==openedEpoch) { "USB-состав изменился. Сеанс P8 остановлен." }
                        check(stopRequested!=snapshot.operationId) { "Операция прервана инженером." } }
                    checkpoint()
                    val candidates=manager.deviceList.values.filter { isMtkPreloader(it.vendorId,it.productId) }
                    require(candidates.size==1) { "Нужен ровно один UniTodi P8 в Preloader." }
                    val device=candidates.single()
                    require(device.deviceName==request.device && device.deviceId==request.deviceId && manager.hasPermission(device)) { "USB-разрешение или устройство изменилось до запуска службы." }
                    val expected=MtkUsbCandidate(device.deviceName,device.deviceId,openedEpoch,true)
                    val selection=MtkUsbSelection()
                    val current={ manager.deviceList[request.device]?.let { MtkUsbCandidate(it.deviceName,it.deviceId,epoch.get(),manager.hasPermission(it)) } }
                    val mode = if (request.recovery) "восстановление" else "обычный"
                    snapshot = snapshot.logFirmware(System.currentTimeMillis(),
                        "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}, ${ru.lumastack.lumawork.BuildConfig.VERSION_NAME}, $mode, SHA-256 комплекта ${request.pkg.sha256}. " +
                            "USB 0E8D:2000 id=${device.deviceId}, t=${SystemClock.elapsedRealtime()} мс, Bulk IN 81/OUT 01, пакет 512 Б, вызов до 16384 Б, лимит OUT $MTK_USB_TIMEOUT_MS мс")
                    val wire=MtkUsbConnection.open(manager,device,{selection.canOpen(expected,current())},checkpoint,trace)
                    link.set(wire)
                    wire.use {
                        checkpoint()
                        publish(snapshot.copy(phase=MtkInstallPhase.Handshake,detail="Чтение идентификаторов Preloader…"))
                        trace.stage = "Preloader"
                        val preloader=MtkPreloaderSession(it)
                        val info=preloader.inspect()
                        publish(snapshot.copy(phase=MtkInstallPhase.LoadingAgent,info=info,agentStarted=true,detail="Проверка и запуск исходного агента в RAM…"))
                        trace.stage = "Загрузка DA"
                        val agent=preloader.loadUpgradeAgent(request.pkg)
                        trace.stage = "Проверка DA и GPT"
                        val inspected = agent.inspectTarget(info)
                        val target = if (request.recovery) {
                            publish(snapshot.copy(detail = "Сверка eMMC и GPT с сохранённой прошивкой…"))
                            agent.inspectRecoveryLayout(inspected, snapshot.recoveryCheckpoints, request.pkg.sha256)
                        } else agent.inspectLayout(inspected)
                        require(target.compatible) { "BOM или GPT не соответствуют проверенному P8KC. FORMAT не отправлен." }
                        val verified = if (request.recovery) "Терминал и комплект совпали с прерванной прошивкой."
                            else "BOM и разметка P8KC подтверждены."
                        publish(snapshot.copy(target=target,detail="$verified eMMC USER ${target.emmc.userSize} байт. Подготовка Firmware Upgrade…"))
                        snapshot = snapshot.logFirmware(System.currentTimeMillis(),
                            "DA OUT/IN=${target.writePacketLength}/${target.readPacketLength} Б")
                        MtkFirmwareWorkflow(agent.upgradeAgent(target,checkpoint),checkpoint=checkpoint,event={ event ->
                            val next=snapshot.afterWriteEvent(event)
                            val force=next.phase!=snapshot.phase || next.pendingAction!=snapshot.pendingAction || next.lastAcknowledgedAction!=snapshot.lastAcknowledgedAction ||
                                event.bytes==0L || event.bytes==event.totalBytes
                            val changed = next.pendingAction != snapshot.pendingAction || next.phase != snapshot.phase ||
                                next.fileName != snapshot.fileName
                            val label = snapshot.pendingAction ?: listOfNotNull(snapshot.phase.name, snapshot.fileName).joinToString(" ")
                            val progress = if (changed) snapshot.bytes else next.bytes
                            val summary = trace.sample(label, progress, changed)
                            if (changed) {
                                trace.beginStage(next.pendingAction ?: next.phase.name)
                            }
                            publish(if (summary == null) next else next.logFirmware(System.currentTimeMillis(), summary), force)
                        }).execute(request.pkg,target)
                    }
                }
            } catch(failure: Exception) { terminal(failure) }
            finally {
                runCatching { link.getAndSet(null)?.close() }
                wake?.let { if(it.isHeld) it.release() };wake=null
                try { withContext(NonCancellable) { archiveOutcome() } }
                finally {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun archiveOutcome() {
        runCatching { FirmwareHistoryStore(FileToolsStore(this)).recordMtkInspection(snapshot.owner, snapshot) }
            .onFailure { android.util.Log.w("MtkFirmware", "Не удалось сохранить историю прошивки P8", it) }
    }

    private fun publish(value: MtkInstallState,force: Boolean=true) {
        val time = System.currentTimeMillis()
        val previous = snapshot
        snapshot = value.copy(updatedAt = time)
        if (previous.phase != value.phase || previous.detail != value.detail) snapshot = snapshot.logFirmware(time)
        if (previous.pendingAction != value.pendingAction) value.pendingAction?.let { snapshot = snapshot.logFirmware(time, "Команда: $it") }
        if (previous.lastAcknowledgedAction != value.lastAcknowledgedAction) value.lastAcknowledgedAction?.let {
            snapshot = snapshot.logFirmware(time, "Подтверждено: $it")
        }
        val now=SystemClock.elapsedRealtime()
        if(force || now-lastPersist>=500) {
            try { store.write(snapshot) }
            catch(failure: Exception) {
                if(snapshot.phase==MtkInstallPhase.WriteComplete) snapshot=snapshot.copy(detail="$MTK_WRITE_SUCCESS. Не удалось сохранить итоговый журнал.")
                throw failure
            }
            lastPersist=now;notifications.notify(NOTIFICATION,notification())
        }
        MtkFirmwareRuntime.mutable.value=snapshot
    }
    private fun terminal(failure: Exception) {
        android.util.Log.w("MtkFirmware","${snapshot.operationId}: firmware service stopped",failure)
        if(snapshot.phase==MtkInstallPhase.WriteComplete) {
            MtkFirmwareRuntime.mutable.value=snapshot
            return
        }
        val phase=if(snapshot.destructiveStarted) MtkInstallPhase.RecoveryRequired else if(failure is CancellationException) MtkInstallPhase.Interrupted else MtkInstallPhase.Failed
        val detail=(failure.message ?: "Сеанс P8 остановлен.")+if(snapshot.destructiveStarted)
            " Требуется восстановление терминала."
            else " Команды изменения eMMC не отправлялись. Отсоедините USB и перезапустите терминал."
        val time = System.currentTimeMillis()
        val presence = runCatching {
            val devices = manager.deviceList.values
            val original = devices.firstOrNull { it.deviceId == MtkFirmwareRuntime.request?.deviceId && isMtkPreloader(it.vendorId, it.productId) }
            val ids = devices.joinToString { "%04X:%04X id=%d".format(it.vendorId, it.productId, it.deviceId) }
            "После сбоя USB=[$ids], исходный P8 виден=${original != null}, разрешение=${original?.let(manager::hasPermission)}"
        }.getOrDefault("Не удалось опросить USB после сбоя")
        synchronized(usbEvents) {
            for (entry in usbEvents) snapshot = snapshot.logFirmware(entry.time, entry.detail)
        }
        val action = snapshot.pendingAction ?: snapshot.phase.name
        snapshot = snapshot.logFirmware(time, presence)
            .logFirmware(time, trace.sample(action, snapshot.bytes, true).orEmpty())
            .logFirmware(time, trace.failure())
        if (snapshot.fileName != null && snapshot.totalBytes > 0L) {
            snapshot = snapshot.logFirmware(time, "${snapshot.fileName}: ${snapshot.bytes} / ${snapshot.totalBytes} байт перед остановкой.")
        }
        snapshot=snapshot.copy(phase=phase,detail=detail,usbPermission=false,updatedAt=time).logFirmware(time)
        runCatching { store.write(snapshot) };MtkFirmwareRuntime.mutable.value=snapshot
    }
    private fun notification(): Notification {
        val open=PendingIntent.getActivity(this,0,Intent(this,MainActivity::class.java),PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this,CHANNEL).setSmallIcon(R.drawable.ic_nav_folder_open).setContentTitle("UniTodi P8 · Firmware Upgrade")
            .setContentText(snapshot.detail).setContentIntent(open).setOngoing(snapshot.active).setOnlyAlertOnce(true)
            .setProgress(100,if(snapshot.totalBytes>0) (snapshot.bytes*100/snapshot.totalBytes).toInt() else 0,snapshot.totalBytes==0L).build()
    }
    private fun interrupt() { job?.cancel();runCatching { link.getAndSet(null)?.close() } }
    override fun onDestroy() {
        interrupt()
        if(registered) { unregisterReceiver(receiver);registered=false }
        val operation=snapshot.operationId
        val cleanup={
            if(snapshot.active && this::store.isInitialized) terminal(CancellationException("Служба P8 остановлена."))
            terminalOperationGate.release(operation);synchronized(Companion) { if(instance===this) instance=null };scope.cancel();stopped.complete(Unit)
        }
        job?.invokeOnCompletion { cleanup() } ?: cleanup()
        super.onDestroy()
    }
    companion object {
        private const val CHANNEL="mtk-firmware"
        private const val NOTIFICATION=0x4d544b
        @Volatile private var instance: MtkFirmwareService?=null
        @Volatile private var stopRequested: String?=null
        internal fun start(context: Context,state: MtkInstallState,pkg: MtkFirmwarePackage,device: String,deviceId: Int,
            recovery: Boolean = false)=synchronized(this) {
            check(instance==null && MtkFirmwareRuntime.state.value?.active!=true) { "Служба P8 ещё занята." }
            check(terminalOperationGate.owner.value==state.operationId && state.usbPermission && !state.destructiveStarted)
            MtkFirmwareRuntime.request=MtkFirmwareRequest(state,pkg,device,deviceId,recovery)
            MtkFirmwareRuntime.mutable.value=state;stopRequested=null
            try { ContextCompat.startForegroundService(context,Intent(context,MtkFirmwareService::class.java).putExtra("operation",state.operationId));Unit }
            catch(failure: Exception) { MtkFirmwareRuntime.mutable.value=null;MtkFirmwareRuntime.request=null;throw failure }
        }
        fun interrupt(operation: String) { stopRequested=operation;instance?.takeIf { it.snapshot.operationId==operation }?.interrupt() }
        internal suspend fun stopForReset(context: Context,owner: String,operation: String) {
            val service=synchronized(this) {
                val current=MtkFirmwareRuntime.state.value
                if(current?.owner!=owner || current.operationId!=operation) return
                stopRequested=operation
                // A queued onStartCommand must not open USB after the user requested reset.
                MtkFirmwareRuntime.mutable.value=current.copy(phase=MtkInstallPhase.Interrupted)
                instance.also {
                    it?.interrupt()
                    context.stopService(Intent(context,MtkFirmwareService::class.java))
                }
            }
            if(service!=null) withTimeout(15_000) { service.stopped.await() }
            terminalOperationGate.release(operation)
        }
    }
}
