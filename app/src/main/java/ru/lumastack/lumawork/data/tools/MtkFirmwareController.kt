package ru.lumastack.lumawork.data.tools

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private val mtkPreparationMutex = Mutex()

data class MtkFirmwareUiState(val installation: MtkInstallState = MtkInstallState(), val firmware: MtkFirmwarePackage? = null,
    val agentVerified: Boolean = false, val loading: Boolean = true, val error: String? = null,val serviceRunning: Boolean=false) {
    val canStartDownload: Boolean get() = !loading && !serviceRunning && agentVerified && firmware!=null && installation.canWrite
    val canStartRecovery: Boolean get() = !loading && !serviceRunning && !installation.active && agentVerified &&
        firmware?.let { pkg -> installation.packageHash == pkg.sha256 && installation.recoveryCheckpoints.any { it.packageHash == pkg.sha256 } } == true
}

/** Visible-screen preparation/permission and diagnostics; long Firmware Upgrade transfers to the foreground service. */
class MtkFirmwareController(context: Context, private val owner: String, private val scope: CoroutineScope,
    private val onResult: suspend (MtkInstallState) -> Unit,
) : AutoCloseable {
    private val context = context.applicationContext
    private val manager = this.context.getSystemService(Context.USB_SERVICE) as UsbManager
    private val store = MtkFirmwareStore(this.context, owner)
    private val mutable = MutableStateFlow(MtkFirmwareUiState(installation = MtkInstallState(owner = owner)))
    val state = mutable.asStateFlow()
    private var job: Job? = null
    private var initialization: Job? = null
    private var resetting = false
    private val link = AtomicReference<MtkWire?>()
    private val epoch = AtomicLong()
    private val selection = MtkUsbSelection()
    private var visible = false
    private var registered = false
    private val permissionAction = "${context.packageName}.MTK_INSPECT_PERMISSION"
    private var permissionResult: String? = null
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == permissionAction) {
                permissionResult = intent.getStringExtra("request")
                return
            }
            if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED || intent.action == UsbManager.ACTION_USB_DEVICE_DETACHED) {
                // A path can be reused between polls. Any bus topology change invalidates an open lease.
                epoch.incrementAndGet()
                if (intent.action == UsbManager.ACTION_USB_DEVICE_DETACHED) {
                    IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                        ?.let { selection.detached(it.deviceName) }
                    link.getAndSet(null)?.close()
                }
            }
        }
    }
    init {
        initialization = scope.launch {
            try { mtkPreparationMutex.withLock {
                val running=MtkFirmwareRuntime.state.value?.takeIf { it.owner==owner && it.active }
                val recovered = running ?: withContext(Dispatchers.IO) { store.read() }
                if(running==null) withContext(Dispatchers.IO) {
                    cleanupMtkImports(store.directory, recovered.packageDirectory?.let(store::packageDirectory))
                }
                mutable.update { it.copy(installation = recovered,serviceRunning=running!=null) }
                val livePackage=MtkFirmwareRuntime.request?.takeIf { running!=null && it.initial.owner==owner }?.pkg
                if (running == null) withContext(Dispatchers.IO) {
                    MtkFirmwarePackageReader(checkpoint = { ensureActive() }).ensureBundledAgent(store.agent) {
                        context.assets.open(MTK_P8_AGENT_ASSET)
                    }
                }
                mutable.update { it.copy(agentVerified = true) }
                if(livePackage!=null) mutable.update { it.copy(firmware=livePackage,agentVerified=true) }
                else recovered.packageDirectory?.let { path ->
                    val pkg = withContext(Dispatchers.IO) { MtkFirmwarePackageReader(checkpoint = { ensureActive() }).inspect(store.packageDirectory(path)) }
                    require(pkg.sha256 == recovered.packageHash) { "Подготовленный комплект изменился. Выберите его заново." }
                    mutable.update { it.copy(firmware = pkg, agentVerified = true) }
                }
                if (!recovered.active) onResult(recovered)
            }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { mutable.update { it.copy(error = failure.message ?: "Не удалось восстановить комплект P8. Выберите его заново.") } }
            finally { mutable.update { it.copy(loading = false) } }
        }
        scope.launch {
            MtkFirmwareRuntime.state.collect { current ->
                if(!resetting && current!=null && current.owner==owner && (current.active || current.operationId==state.value.installation.operationId)) {
                    mutable.update { it.copy(installation=current,serviceRunning=current.active) }
                    if(!current.active) onResult(current)
                }
            }
        }
    }
    fun setVisible(value: Boolean) {
        visible = value
        if (value && !registered) {
            ContextCompat.registerReceiver(context, receiver, IntentFilter().apply {
                addAction(permissionAction)
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED); addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            }, ContextCompat.RECEIVER_NOT_EXPORTED)
            registered = true
        } else if (!value) {
            cancelInspection()
            if (registered) { context.unregisterReceiver(receiver); registered = false }
        }
    }
    fun preparePackage(open: suspend () -> InputStream) {
        if (!state.value.agentVerified) { mutable.update { it.copy(error = "Встроенный Download Agent не подготовлен. Откройте вкладку P8 заново.") }; return }
        prepare {
            val before = state.value.firmware
            val target = File(store.directory, "package-${UUID.randomUUID()}")
            var last = 0L
            val reader = MtkFirmwarePackageReader(checkpoint = { ensureActive() }, progress = { name, bytes, total ->
                val now = System.currentTimeMillis()
                if (now - last >= 200 || bytes == total) { last = now; mutable.update { it.copy(installation = it.installation.copy(fileName = name, bytes = bytes, totalBytes = total)) } }
            })
            val pkg = open().use { reader.prepare(it, target, store.agent) }
            try {
                persist(state.value.installation.copy(phase = MtkInstallPhase.Prepared, packageDirectory = target.path, packageHash = pkg.sha256,
                    detail = "Проверены scatter, 18 образов и обе ступени агента. Нажмите Download и подключите выключенный P8 после приглашения.", fileName = null, bytes = 0, totalBytes = 0))
                mutable.update { it.copy(firmware = pkg) }
                before?.directory?.takeIf { it != target }?.let { store.packageDirectory(it.path).deleteRecursively() }
            } catch (failure: Throwable) { if (state.value.firmware?.directory != target) target.deleteRecursively(); throw failure }
        }
    }
    private fun prepare(block: suspend CoroutineScope.() -> Unit) {
        if (resetting || state.value.loading || state.value.installation.active || job?.isActive == true || terminalOperationGate.owner.value != null) {
            mutable.update { it.copy(error = "Дождитесь завершения текущей операции, затем выберите комплект повторно. Скачанный ZIP остаётся в FTP-файлах.") }
            return
        }
        mutable.update { it.copy(loading = true, error = null) }
        job = scope.launch {
            try { withContext(Dispatchers.IO) { mtkPreparationMutex.withLock {
                persist(state.value.installation.freshOperation(UUID.randomUUID().toString(),MtkInstallPhase.Preparing,false,"Проверка локальных файлов…")); block()
            } } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                withContext(Dispatchers.IO) { persist(state.value.installation.copy(phase = MtkInstallPhase.Failed,
                    detail = failure.message ?: "Комплект не подготовлен.")) }
                mutable.update { it.copy(error = failure.message ?: "Не удалось подготовить комплект.") }
            } finally { mutable.update { it.copy(loading = false) } }
        }
    }
    fun inspect() = startInspection(loadAgent = false)
    fun inspectAgent() = startInspection(loadAgent = true)
    fun download() = startInspection(loadAgent=true,upgrade=true)
    fun recoverFirmware() = startInspection(loadAgent = true, upgrade = true, recovery = true)

    private fun startInspection(loadAgent: Boolean, upgrade: Boolean = false, recovery: Boolean = false) {
        if (resetting || !visible || state.value.loading || job?.isActive == true) return
        if (upgrade && !(if (recovery) state.value.canStartRecovery else state.value.canStartDownload)) return
        if (loadAgent && !state.value.agentVerified) { mutable.update { it.copy(error = "Встроенный Download Agent не подготовлен. Откройте вкладку P8 заново.") }; return }
        val operation = UUID.randomUUID().toString()
        if (!terminalOperationGate.tryAcquire(operation)) { mutable.update { it.copy(error = "USB занят другой операцией.") }; return }
        val waitingMessage = when {
            recovery -> "Подключите выключенный P8, на котором была прервана прошивка."
            upgrade -> "Подключите выключенный P8 по USB для прошивки."
            loadAgent -> "Проверка терминала. Подключите выключенный P8. Агент запустится в RAM без записи eMMC."
            else -> "Проверка USB. Подключите выключенный P8 для чтения идентификаторов Preloader."
        }
        val reconnectMessage = "Этот сеанс Preloader уже использован. Отсоедините USB, выключите P8 и подключите его снова."
        val bootRomMessage = "MediaTek обнаружен в BootROM (0E8D:0003). Для этой процедуры нужен Preloader (0E8D:2000)."
        mutable.update { it.copy(error = null,serviceRunning=false, installation = it.installation.freshOperation(operation,
            if(upgrade) MtkInstallPhase.VerifyingFiles else MtkInstallPhase.WaitingForUsb,upgrade,
            when {
                recovery -> "Восстановление P8. Проверка комплекта перед подключением терминала."
                upgrade -> "Проверка исходных файлов перед Download. Пока не подключайте терминал."
                else -> waitingMessage
            }).copy(startedAt = if (upgrade) System.currentTimeMillis() else 0L)) }
        val transferred=AtomicBoolean(false)
        job = scope.launch {
            var bootRomObserved = false
            try {
                withContext(Dispatchers.IO) {
                    persist(state.value.installation)
                    if(upgrade) {
                        val before=requireNotNull(state.value.firmware)
                        var last=0L
                        val checked=MtkFirmwarePackageReader(checkpoint={ensureActive()},progress={name,bytes,total ->
                            val now=System.nanoTime()
                            if(bytes==total || now-last>200_000_000) {
                                last=now;mutable.update { it.copy(installation=it.installation.copy(fileName=name,bytes=bytes,totalBytes=total)) }
                            }
                        }).inspect(before.directory)
                        require(checked.sha256==before.sha256) { "Комплект изменился после подготовки." }
                        mutable.update { it.copy(firmware=checked) }
                        persist(state.value.installation.copy(phase=MtkInstallPhase.WaitingForUsb,fileName=null,bytes=0,totalBytes=0,
                            detail=waitingMessage))
                    }
                }
                var permissionRequest: String? = null
                withTimeout(120_000) {
                    while (true) {
                        ensureActive()
                        val attached = manager.deviceList.values
                        val devices = attached.filter { isMtkPreloader(it.vendorId, it.productId) }
                        val candidates = devices.map { MtkUsbCandidate(it.deviceName, it.deviceId, epoch.get(), manager.hasPermission(it)) }
                        val chosen = selection.select(candidates)
                        val reconnect = chosen != null && selection.needsReconnect(chosen)
                        if (chosen != null && !reconnect) {
                            val device = devices.single()
                            if (!chosen.permission) {
                                if (state.value.installation.phase != MtkInstallPhase.Permission) withContext(Dispatchers.IO) {
                                    persist(state.value.installation.copy(phase = MtkInstallPhase.Permission, usbPermission = false,
                                        detail = "Разрешите USB-доступ. Если терминал исчезнет, переподключите выключенный P8."))
                                }
                                val request = "$operation:${chosen.epoch}:${chosen.deviceId}"
                                if (permissionRequest != request) {
                                    permissionRequest = request
                                    val intent = Intent(permissionAction).setPackage(context.packageName).putExtra("request", request)
                                    val pending = PendingIntent.getBroadcast(context, device.deviceId, intent,
                                        PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                                    manager.requestPermission(device, pending)
                                } else if (permissionResult == request && !manager.hasPermission(device)) {
                                    throw MtkProtocolException("USB-доступ не предоставлен. Переподключите выключенный P8 и разрешите доступ.")
                                }
                            } else {
                                selection.markUsed(chosen)
                                withContext(Dispatchers.IO) {
                                    persist(state.value.installation.copy(phase = MtkInstallPhase.Handshake, usbPermission = true, detail = "Чтение идентификаторов Preloader…"))
                                    if(upgrade) {
                                        MtkFirmwareService.start(context,state.value.installation,requireNotNull(state.value.firmware),device.deviceName,device.deviceId,recovery)
                                        transferred.set(true)
                                    } else {
                                    val current = {
                                        manager.deviceList[chosen.key]?.let { MtkUsbCandidate(it.deviceName, it.deviceId, epoch.get(), manager.hasPermission(it)) }
                                    }
                                    check(selection.canOpen(chosen, current())) { "Терминал изменился после разрешения USB." }
                                    val wire = MtkUsbConnection.open(manager, device, { selection.canOpen(chosen, current()) }, {
                                        ensureActive()
                                        check(epoch.get() == chosen.epoch) { "Терминал изменился во время обмена USB." }
                                    })
                                    link.set(wire)
                                    try { wire.use {
                                        val preloader = MtkPreloaderSession(it)
                                        val info = preloader.inspect()
                                        if (loadAgent) {
                                            // Journal the possibility of RAM execution before SEND_DA/JUMP_DA.
                                            persist(state.value.installation.copy(phase = MtkInstallPhase.LoadingAgent, info = info, agentStarted = true,
                                                detail = "Проверка и запуск исходного агента в RAM. eMMC не записывается."))
                                            val source = state.value.firmware?.agent ?: store.agent
                                            val agent = preloader.loadAgent(source)
                                            val inspected = agent.inspectTarget(info)
                                            persist(state.value.installation.copy(target = inspected, detail = "Параметры агента прочитаны. Проверка PGPT/SGPT, CRC и границ разделов…"))
                                            val target = agent.inspectLayout(inspected)
                                            persist(state.value.installation.copy(phase = MtkInstallPhase.AgentInspected, target = target,
                                                detail = "Агент в RAM ответил: MT6761; eMMC USER ${target.emmc.userSize} байт; DRAM ${target.ram.dramSize} байт; тип таблицы ${target.partitionTableKind}. " +
                                                    "PGPT/SGPT и CRC проверены; ${target.gpt!!.partitions.size} разделов; " +
                                                    (if (target.gpt.matchesP8Profile) "разметка совпала с профилем. " else "разметка отличается от профиля, запись заблокирована. ") +
                                                    (target.boardName?.let { "BOM boot_a: $it. " } ?: "BOM не подтверждён. ") +
                                                    (if (target.compatible) "BOM и параметры совпали с проверенным профилем P8KC. " else "Совместимость с P8KC не подтверждена. ") +
                                                    "Команды записи eMMC не отправлялись. Отсоедините USB и перезапустите терминал."))
                                        } else persist(state.value.installation.copy(phase = MtkInstallPhase.Inspected, info = info,
                                            detail = "Preloader ответил: SoC 0x%04X, HW 0x%04X/0x%04X, SW 0x%04X. Для проверки модели отсоедините USB, выключите P8 и нажмите «Проверить терминал».".format(info.hwCode, info.hwSubCode, info.hwVersion, info.swVersion)))
                                    } } finally { link.compareAndSet(wire, null) }
                                    }
                                }
                                break
                            }
                        } else {
                            if (attached.any { isMtkBootRom(it.vendorId, it.productId) }) bootRomObserved = true
                            permissionRequest = null
                            val detail = when {
                                reconnect -> reconnectMessage
                                bootRomObserved -> bootRomMessage
                                else -> waitingMessage
                            }
                            if (state.value.installation.detail != detail) withContext(Dispatchers.IO) {
                                persist(state.value.installation.copy(phase = MtkInstallPhase.WaitingForUsb, usbPermission = false, detail = detail))
                            }
                        }
                        delay(100)
                    }
                }
                if(!transferred.get()) onResult(state.value.installation)
            } catch (failure: Exception) {
                if(transferred.get()) return@launch
                if (failure !is CancellationException) android.util.Log.w("MtkFirmware", "$operation: diagnostic exchange failed", failure)
                withContext(NonCancellable + Dispatchers.IO) {
                    val interrupted = failure is CancellationException && failure !is TimeoutCancellationException
                    val message = when {
                        interrupted -> "Ожидание или диагностика остановлены. eMMC не изменялась."
                        failure is TimeoutCancellationException -> when {
                            state.value.installation.detail == reconnectMessage -> reconnectMessage
                            state.value.installation.phase == MtkInstallPhase.Permission -> "Истекло время ожидания разрешения USB."
                            bootRomObserved -> bootRomMessage
                            else -> "Не дождались MediaTek Preloader (0E8D:2000)."
                        }
                        else -> failure.message ?: "Не удалось прочитать Preloader. Переподключите выключенный P8 и повторите проверку."
                    }
                    val result = state.value.installation.copy(phase = if (interrupted) MtkInstallPhase.Interrupted else MtkInstallPhase.Failed,
                        usbPermission = false, detail = message +
                            if (state.value.installation.agentStarted) " Агент мог остаться в RAM. Отсоедините USB и перезапустите терминал." else "")
                    persist(result); onResult(result)
                }
                if (failure is CancellationException) throw failure
            } finally { runCatching { link.getAndSet(null)?.close() }; if(!transferred.get()) terminalOperationGate.release(operation) }
        }
        // Even cancellation before the first coroutine instruction must release the lease.
        job?.invokeOnCompletion { if(!transferred.get()) terminalOperationGate.release(operation) }
    }
    fun cancelInspection() {
        if(MtkFirmwareRuntime.state.value?.let { it.active && it.operationId==state.value.installation.operationId }==true) return
        if (state.value.installation.phase in listOf(MtkInstallPhase.WaitingForUsb, MtkInstallPhase.Permission, MtkInstallPhase.Handshake, MtkInstallPhase.LoadingAgent,MtkInstallPhase.VerifyingFiles)) {
            job?.cancel(); runCatching { link.getAndSet(null)?.close() }
        }
    }
    fun emergencyStop()=MtkFirmwareService.interrupt(state.value.installation.operationId)
    suspend fun reset() {
        check(!resetting)
        resetting=true
        try {
            mutable.update { it.copy(loading=true,error=null) }
            initialization?.cancelAndJoin()
            job?.cancel();runCatching { link.getAndSet(null)?.close() };job?.join()
            val operation=state.value.installation.operationId
            withContext(Dispatchers.IO) {
                MtkFirmwareService.stopForReset(context,owner,operation)
                mtkPreparationMutex.withLock {
                    val previous=runCatching { store.read() }.getOrElse { state.value.installation }
                    onResult(previous)
                    val reader=MtkFirmwarePackageReader(checkpoint={ensureActive()})
                    reader.ensureBundledAgent(store.agent) { context.assets.open(MTK_P8_AGENT_ASSET) }
                    val pkg=state.value.firmware ?: previous.packageDirectory?.let { path ->
                        try { reader.inspect(store.packageDirectory(path)) }
                        catch(cancelled: CancellationException) { throw cancelled }
                        catch(_: Exception) { null }
                    }
                    val fresh=previous.copy(packageDirectory=pkg?.directory?.path,packageHash=pkg?.sha256)
                        .resetForNewOperation(UUID.randomUUID().toString())
                    persist(fresh)
                    MtkFirmwareRuntime.mutable.update { current ->
                        if(current?.owner==owner && current.operationId==operation) fresh else current
                    }
                    if(MtkFirmwareRuntime.request?.initial?.operationId==operation) MtkFirmwareRuntime.request=null
                    mutable.update { it.copy(firmware=pkg,agentVerified=true,serviceRunning=false,error=null) }
                }
            }
        } finally {
            resetting=false
            val current=MtkFirmwareRuntime.state.value
            mutable.update { value -> value.copy(loading=false,
                installation=if(current?.owner==owner && current.operationId==value.installation.operationId) current else value.installation,
                serviceRunning=if(current?.owner==owner && current.operationId==value.installation.operationId) current.active else value.serviceRunning) }
        }
    }
    fun confirmBoot() {
        val before=state.value.installation
        if(before.phase!=MtkInstallPhase.WriteComplete || before.bootConfirmedAt!=null) return
        scope.launch {
            try {
                val updated = withContext(Dispatchers.IO) { store.confirmBoot(before.operationId, System.currentTimeMillis()) }
                    ?: return@launch
                mutable.update { if (it.installation.operationId == updated.operationId) it.copy(installation = updated) else it }
                MtkFirmwareRuntime.mutable.update { if (it?.operationId == updated.operationId) updated else it }
                onResult(updated)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { mutable.update { it.copy(error = "Не удалось сохранить подтверждение загрузки.") } }
        }
    }
    private fun persist(value: MtkInstallState) {
        val time = System.currentTimeMillis()
        val updated = value.copy(updatedAt = time).logFirmware(time)
        store.write(updated)
        mutable.update { it.copy(installation = updated) }
        android.util.Log.i("MtkFirmware", "${updated.operationId} ${updated.phase}: ${updated.detail}")
    }
    override fun close() { setVisible(false) }
}
