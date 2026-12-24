package ru.lumastack.lumawork.data.tools

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import java.io.EOFException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

fun isMtkPreloader(vendorId: Int, productId: Int) = vendorId == 0x0e8d && productId == 0x2000
internal fun isMtkBootRom(vendorId: Int, productId: Int) = vendorId == 0x0e8d && productId == 0x0003
internal data class MtkUsbCandidate(val key: String, val deviceId: Int, val epoch: Long, val permission: Boolean)
internal class MtkUsbSelection {
    // Closing UsbDeviceConnection does not restart the terminal's Preloader.
    private var used: MtkUsbCandidate? = null

    fun markUsed(candidate: MtkUsbCandidate) {
        used = candidate
    }

    fun detached(key: String) {
        if (used?.key == key) used = null
    }

    fun needsReconnect(candidate: MtkUsbCandidate): Boolean =
        used?.let { it.key == candidate.key && it.deviceId == candidate.deviceId } == true

    fun select(candidates: List<MtkUsbCandidate>): MtkUsbCandidate? {
        if (candidates.size > 1) throw MtkProtocolException("Подключено несколько MTK-устройств. Оставьте один тестовый P8.")
        if (candidates.isEmpty()) used = null
        return candidates.singleOrNull()
    }
    fun canOpen(expected: MtkUsbCandidate, current: MtkUsbCandidate?) = current != null && expected.permission && current.permission &&
        expected.key == current.key && expected.deviceId == current.deviceId && expected.epoch == current.epoch
}

internal fun configureMtkPreloaderCdc(transfer: (Int, Int, Int, ByteArray?) -> Int) {
    fun controlOut(request: Int, value: Int, bytes: ByteArray? = null) {
        val expected = bytes?.size ?: 0
        val started = System.nanoTime()
        val result = transfer(0x21, request, value, bytes)
        if (result != expected) {
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            throw MtkProtocolException("MTK: CDC-запрос 0x%02X не подтверждён (результат %d, ожидалось %d байт, %d мс)."
                .format(request, result, expected, elapsedMs))
        }
    }
    fun baud(value: Int) = controlOut(0x20, 0, ByteBuffer.allocate(7).order(ByteOrder.LITTLE_ENDIAN)
        .putInt(value).put(0).put(0).put(8).array())

    // The captured writes set all line settings. GET_LINE_CODING would only read old values
    // and could consume the Preloader's short handshake window.
    baud(115200)
    controlOut(0x22, 2)
    controlOut(0x22, 3)
    baud(921600)
    controlOut(0x23, 0)
    controlOut(0x22, 3)
}

internal object MtkUsbConnection {
    fun open(manager: UsbManager, device: UsbDevice, stillCurrent: () -> Boolean, checkpoint: () -> Unit, diagnostics: MtkUsbDiagnostics? = null): MtkWire {
        require(isMtkPreloader(device.vendorId, device.productId)) { "Нужен MediaTek Preloader 0E8D:2000." }
        require(stillCurrent() && manager.hasPermission(device)) { "Устройство отключено или USB-разрешение устарело. Переподключите терминал." }
        val interfaces = (0 until device.interfaceCount).map(device::getInterface)
        val data = interfaces.singleOrNull { it.id == 0 && it.alternateSetting == 0 && it.interfaceClass == 0x0a }
            ?: throw MtkProtocolException("MTK: data interface не соответствует проверенному профилю.")
        val control = interfaces.singleOrNull { it.id == 1 && it.alternateSetting == 0 && it.interfaceClass == 2 && it.interfaceSubclass == 2 && it.interfaceProtocol == 1 }
            ?: throw MtkProtocolException("MTK: CDC control interface не соответствует профилю.")
        val endpoints = (0 until data.endpointCount).map(data::getEndpoint)
        val input = endpoints.singleOrNull { it.address == 0x81 && it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.maxPacketSize == 512 }
            ?: throw MtkProtocolException("MTK: не найден Bulk IN 0x81/512.")
        val output = endpoints.singleOrNull { it.address == 0x01 && it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.maxPacketSize == 512 }
            ?: throw MtkProtocolException("MTK: не найден Bulk OUT 0x01/512.")
        val connection = manager.openDevice(device) ?: throw MtkProtocolException("Не удалось открыть MTK USB.")
        var dataClaimed = false; var controlClaimed = false
        val closed = AtomicBoolean(false)
        fun checkAttached(stage: String) {
            if (manager.deviceList[device.deviceName]?.deviceId != device.deviceId)
                throw EOFException("MTK: Preloader/DA отключился от USB ($stage).")
            checkpoint()
        }
        val io = object : MtkBulkIo {
            override fun read(bytes: ByteArray, offset: Int, count: Int, timeoutMs: Int): Int {
                // Owner checks its attach epoch/cancellation in MtkStreamWire's checkpoint and
                // closes this connection on detach. Keep Binder enumeration out of the timed
                // Preloader exchange, especially between JUMP_DA's address echo and status.
                check(!closed.get()) { "MTK USB отключён." }
                val result = connection.bulkTransfer(input, bytes, offset, count, timeoutMs)
                if (result < 0) checkAttached("Bulk IN, результат $result")
                return result
            }
            override fun write(bytes: ByteArray, offset: Int, count: Int): Int {
                check(!closed.get()) { "MTK USB отключён." }
                return connection.bulkTransfer(output, bytes, offset, count, MTK_USB_TIMEOUT_MS)
            }
            override fun close() {
                if (!closed.compareAndSet(false, true)) return
                try {
                    if (controlClaimed) runCatching { connection.releaseInterface(control) }
                    if (dataClaimed) runCatching { connection.releaseInterface(data) }
                } finally { connection.close() }
            }
        }
        try {
            // Samsung's kernel binds both Preloader interfaces to cdc_acm (observed on SM-T595).
            // Android's force flag disconnects that kernel driver; it does not bypass USB permission.
            dataClaimed = connection.claimInterface(data, true)
            if (!dataClaimed) throw MtkProtocolException("MTK: data interface занят.")
            controlClaimed = connection.claimInterface(control, true)
            if (!controlClaimed) throw MtkProtocolException("MTK: CDC control interface занят.")
            check(stillCurrent() && manager.hasPermission(device)) { "MTK изменился во время открытия USB." }
            android.util.Log.i("MtkFirmware", "USB 0E8D:2000 data=0 class=0A IN=81 OUT=01 packet=512 control=1 class=02 claimed")
            configureMtkPreloaderCdc { type, request, value, bytes ->
                checkpoint()
                val size = bytes?.size ?: 0
                val result = connection.controlTransfer(type, request, value, control.id, bytes, size, 1000)
                if (result != size) checkAttached("CDC 0x%02X".format(request))
                result
            }
            return MtkStreamWire(io, checkpoint).also { it.diagnostics = diagnostics }
        } catch (failure: Throwable) { io.close(); throw failure }
    }
}
