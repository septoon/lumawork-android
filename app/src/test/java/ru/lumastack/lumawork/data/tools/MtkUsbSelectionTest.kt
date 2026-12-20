package ru.lumastack.lumawork.data.tools

import org.junit.Assert.*
import org.junit.Test

class MtkUsbSelectionTest {
    @Test fun used_preloader_requires_reconnection_even_if_another_usb_device_changes() {
        val selection = MtkUsbSelection()
        val device = MtkUsbCandidate("/usb/1", 1, 2, true)
        assertFalse(selection.needsReconnect(device))
        selection.markUsed(device)
        selection.detached("/usb/2")
        assertTrue(selection.needsReconnect(device.copy(epoch = 3)))
        assertFalse(selection.needsReconnect(device.copy(key = "/usb/3", deviceId = 3)))
        selection.detached(device.key)
        assertFalse(selection.needsReconnect(device.copy(epoch = 4)))
        selection.markUsed(device)
        selection.select(emptyList())
        assertFalse(selection.needsReconnect(device))
    }

    @Test fun preloader_setup_sends_required_configuration_without_reading_old_line_coding() {
        val requests = mutableListOf<Triple<Int, Int, List<Byte>?>>()
        configureMtkPreloaderCdc { type, request, value, bytes ->
            if (type == 0xa1 && request == 0x21) -1
            else {
                assertEquals(0x21, type)
                requests += Triple(request, value, bytes?.toList())
                bytes?.size ?: 0
            }
        }

        assertEquals(listOf(
            Triple(0x20, 0, byteArrayOf(0, -62, 1, 0, 0, 0, 8).toList()),
            Triple(0x22, 2, null), Triple(0x22, 3, null),
            Triple(0x20, 0, byteArrayOf(0, 16, 14, 0, 0, 0, 8).toList()),
            Triple(0x23, 0, null), Triple(0x22, 3, null),
        ), requests)
    }

    @Test fun preloader_setup_stops_if_a_required_control_write_is_short() {
        val requests = mutableListOf<Int>()
        val error = assertThrows(MtkProtocolException::class.java) {
            configureMtkPreloaderCdc { _, request, _, bytes ->
                requests += request
                requireNotNull(bytes).size - 1
            }
        }
        assertEquals(listOf(0x20), requests)
        assertTrue(error.message.orEmpty().contains("0x20"))
    }

    @Test fun only_captured_preloader_id_is_accepted() {
        assertTrue(isMtkPreloader(0x0e8d, 0x2000))
        assertFalse(isMtkPreloader(0x0e8d, 0x0003)); assertFalse(isMtkPreloader(0x0e8d, 0x2001))
    }
    @Test fun wait_before_attach_delayed_permission_multiple_devices_and_reused_path() {
        val selection = MtkUsbSelection()
        assertNull(selection.select(emptyList()))
        val candidate = MtkUsbCandidate("/usb/1", 1, 2, false)
        assertEquals(candidate, selection.select(listOf(candidate)))
        assertFalse(selection.canOpen(candidate, candidate))
        val granted = candidate.copy(permission = true)
        assertTrue(selection.canOpen(granted, granted))
        assertFalse(selection.canOpen(granted, null))
        assertFalse(selection.canOpen(granted, granted.copy(epoch = 3)))
        assertFalse(selection.canOpen(granted, granted.copy(deviceId = 2)))
        assertThrows(MtkProtocolException::class.java) { selection.select(listOf(granted, granted.copy(key="/usb/2"))) }
    }
}
