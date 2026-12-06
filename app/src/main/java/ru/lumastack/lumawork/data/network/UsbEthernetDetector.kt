package ru.lumastack.lumawork.data.network

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbManager
import java.io.File
import java.util.Locale

internal class UsbEthernetDetector(context: Context) {
    private val manager = context.getSystemService(UsbManager::class.java)

    fun adapters(kernelInterfaces: Map<String, File>): List<UsbEthernetAdapter>? = runCatching {
        val devices = manager?.deviceList?.values ?: return null
        val interfaceUsbPaths = kernelInterfaces.mapValues { (_, path) -> path.usbDevicePath() }
        devices.mapNotNull { usb ->
            val chipset = ethernetChipset(usb.vendorId, usb.productId)
            val ethernetDescriptor = isUsbEthernetDescriptor(usb.deviceClass, usb.deviceSubclass) ||
                (0 until usb.interfaceCount).any { index ->
                    val descriptor = usb.getInterface(index)
                    isUsbEthernetDescriptor(descriptor.interfaceClass, descriptor.interfaceSubclass)
                }
            val matchingInterfaces = interfaceUsbPaths.filterValues { it == usb.deviceName }.keys
            val ethernetDriver = matchingInterfaces.any { name ->
                kernelInterfaces[name]?.let { File(it, "device/driver").readLinkName() } in usbEthernetDrivers
            }
            if (chipset == null && !ethernetDescriptor && !ethernetDriver) return@mapNotNull null
            UsbEthernetAdapter(
                name = usb.productName?.takeIf(String::isNotBlank),
                vendorProduct = String.format(Locale.ROOT, "%04X:%04X", usb.vendorId, usb.productId),
                chipset = chipset,
                interfaceNames = matchingInterfaces,
            )
        }.sortedWith(compareBy(UsbEthernetAdapter::vendorProduct, UsbEthernetAdapter::name))
    }.getOrNull()

    private fun File.usbDevicePath(): String? {
        val device = runCatching { File(this, "device").canonicalFile }.getOrNull() ?: return null
        // USB interface paths end in :configuration.interface. Their parent is the USB device.
        val usbDevice = if (':' in device.name) device.parentFile ?: return null else device
        val bus = File(usbDevice, "busnum").readValue()?.toIntOrNull() ?: return null
        val address = File(usbDevice, "devnum").readValue()?.toIntOrNull() ?: return null
        return String.format(Locale.ROOT, "/dev/bus/usb/%03d/%03d", bus, address)
    }

    private fun File.readLinkName(): String? = runCatching {
        canonicalFile.name.takeIf { it != name }
    }.getOrNull()

    private companion object {
        val usbEthernetDrivers = setOf("r8152", "asix", "ax88179_178a", "lan78xx", "smsc75xx", "smsc95xx")
    }
}

internal fun File.readValue(): String? = runCatching {
    bufferedReader().use { it.readLine()?.trim() }
}.getOrNull()

internal fun isUsbEthernetDescriptor(deviceClass: Int, subclass: Int): Boolean =
    deviceClass == UsbConstants.USB_CLASS_COMM && subclass in setOf(0x06, 0x0C, 0x0D) // CDC ECM, EEM, NCM.

internal fun ethernetChipset(vendorId: Int, productId: Int): String? = when (vendorId to productId) {
    0x0bda to 0x8152 -> "Realtek RTL8152"
    0x0bda to 0x8153 -> "Realtek RTL8153"
    0x0bda to 0x8156 -> "Realtek RTL8156"
    0x0b95 to 0x1790 -> "ASIX AX88179"
    0x0b95 to 0x178a -> "ASIX AX88178A"
    0x0b95 to 0x772a -> "ASIX AX88772A"
    else -> null
}
