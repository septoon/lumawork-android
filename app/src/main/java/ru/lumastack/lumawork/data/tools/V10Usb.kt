package ru.lumastack.lumawork.data.tools

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import java.io.Closeable
import kotlinx.coroutines.delay

internal fun UsbEquipment.isV10Candidate() = vendorId == 0x0103 && productId == 0x6061

internal class V10Usb private constructor(
    private val connection: UsbDeviceConnection,
    data: UsbInterface,
    private val trace: (String) -> Unit,
) : V10Wire, Closeable {
    private val endpoints = (0 until data.endpointCount).map(data::getEndpoint)
        .filter { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK }
    private val input = endpoints.single { it.address == 0x81 }
    private val output = endpoints.single { it.address == 0x01 }
    var sent = 0
        private set
    var received = 0
        private set
    var zeroPackets = 0
        private set
    var readFailures = 0
        private set

    override fun write(bytes: ByteArray) {
        var offset = 0
        while (offset < bytes.size) {
            val count = connection.bulkTransfer(output, bytes, offset, minOf(1024, bytes.size - offset), 5000)
            check(count > 0) { "USB OUT 01: $count, передано $offset из ${bytes.size} байт кадра." }
            offset += count
            sent += count
        }
    }

    override fun read(timeout: Int): ByteArray? {
        val bytes = ByteArray(1024)
        val count = connection.bulkTransfer(input, bytes, bytes.size, timeout)
        if (count < 0) {
            readFailures++
            trace("USB IN 0x81 · bulkTransfer вернул $count · лимит $timeout мс · получено ранее $received байт · ZLP $zeroPackets")
            return null
        }
        if (count == 0) zeroPackets++
        received += count
        return bytes.copyOf(count)
    }

    private fun configure(baud: Int) {
        val line = byteArrayOf(baud.toByte(), (baud shr 8).toByte(), (baud shr 16).toByte(), 0, 0, 0, 8)
        fun coding(): Int {
            val count = connection.controlTransfer(0x21, 0x20, 0, 0, line, line.size, 1000)
            trace("CDC · $baud 8N1 · SET_LINE_CODING · $count/${line.size} байт")
            return count
        }
        check(coding() == line.size && lines(3) && coding() == line.size) { "CDC: ошибка настройки $baud 8N1." }
    }

    private fun lines(value: Int): Boolean {
        val result = connection.controlTransfer(0x21, 0x22, value, 0, null, 0, 1000)
        trace("CDC · SET_CONTROL_LINE_STATE $value · результат $result")
        return result == 0
    }

    override fun close() {
        try { lines(2) } finally { connection.close() }
    }

    companion object {
        suspend fun open(manager: UsbManager, key: String, trace: (String) -> Unit): V10Usb {
            val device = manager.deviceList.values.singleOrNull { it.vendorId == 0x0103 && it.productId == 0x6061 }
            val permitted = device != null && manager.hasPermission(device)
            trace("USB · один V10: ${device != null} · выбранное подключение: ${device?.deviceName == key} · разрешение: $permitted")
            require(device != null && device.deviceName == key && permitted) {
                "Подключите один V10 и разрешите доступ USB."
            }
            val interfaces = (0 until device.interfaceCount).map(device::getInterface).filter { it.alternateSetting == 0 }
            val control = interfaces.singleOrNull { it.id == 0 && it.interfaceClass == 2 && it.interfaceSubclass == 2 }
            val data = interfaces.singleOrNull { it.id == 1 && it.interfaceClass == 10 }
            require(control != null && data != null) { "Профиль USB не соответствует CDC V10." }
            val connection = manager.openDevice(device) ?: error("Не удалось открыть USB V10.")
            try {
                check(connection.claimInterface(control, true) && connection.claimInterface(data, true)) {
                    "Интерфейс USB занят. Закройте другие USB-приложения."
                }
                return V10Usb(connection, data, trace).apply {
                    trace("CDC · интерфейсы 0/1 открыты · размеры пакетов OUT ${output.maxPacketSize}, IN ${input.maxPacketSize}")
                    configure(38400)
                    check(lines(2)) { "Ошибка переключения CDC V10." }
                    delay(70)
                    configure(115200)
                }
            } catch (failure: Throwable) {
                connection.close()
                throw failure
            }
        }
    }
}
