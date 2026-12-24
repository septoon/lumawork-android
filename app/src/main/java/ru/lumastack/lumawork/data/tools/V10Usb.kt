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
) : V10Wire, Closeable {
    private val endpoints = (0 until data.endpointCount).map(data::getEndpoint)
        .filter { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK }
    private val input = endpoints.single { it.address == 0x81 }
    private val output = endpoints.single { it.address == 0x01 }
    var sent = 0
        private set
    var received = 0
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

    override fun read(timeout: Int): ByteArray {
        val bytes = ByteArray(1024)
        val count = connection.bulkTransfer(input, bytes, bytes.size, timeout)
        if (count <= 0) return byteArrayOf()
        received += count
        return bytes.copyOf(count)
    }

    private fun configure(baud: Int) {
        val line = byteArrayOf(baud.toByte(), (baud shr 8).toByte(), (baud shr 16).toByte(), 0, 0, 0, 8)
        fun coding() = connection.controlTransfer(0x21, 0x20, 0, 0, line, line.size, 1000)
        check(coding() == line.size && lines(3) && coding() == line.size) { "CDC: ошибка настройки $baud 8N1." }
    }

    private fun lines(value: Int) = connection.controlTransfer(0x21, 0x22, value, 0, null, 0, 1000) == 0

    override fun close() {
        try { lines(2) } finally { connection.close() }
    }

    companion object {
        suspend fun open(manager: UsbManager, key: String): V10Usb {
            val device = manager.deviceList.values.singleOrNull { it.vendorId == 0x0103 && it.productId == 0x6061 }
            require(device != null && device.deviceName == key && manager.hasPermission(device)) {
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
                return V10Usb(connection, data).apply {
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
