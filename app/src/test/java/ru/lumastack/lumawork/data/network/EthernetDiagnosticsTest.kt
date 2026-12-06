package ru.lumastack.lumawork.data.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EthernetDiagnosticsTest {
    @Test
    fun legacyEventNeedsAnIdentifiedEthernetInterface() {
        assertEquals(TetheringState.Unknown, legacyTetheringState(setOf("eth0"), emptySet()))
        assertEquals(TetheringState.Active(setOf("eth0")), legacyTetheringState(setOf("eth0", "wlan0"), setOf("eth0")))
        assertEquals(TetheringState.Unknown, legacyTetheringState(setOf("rndis0"), setOf("eth0")))
        assertEquals(TetheringState.Inactive, legacyTetheringState(emptySet(), emptySet()))
        assertEquals(TetheringState.Unknown, legacyTetheringState(null, setOf("eth0")))
    }

    @Test
    fun typedTetheringCallbackOverridesUnclassifiedLegacyNames() {
        val legacy = legacyTetheringState(setOf("eth0"), setOf("eth0"))
        assertEquals(TetheringState.Inactive, resolveTetheringState(emptySet(), legacy))
        assertEquals(
            TetheringState.Active(setOf("enx1")),
            resolveTetheringState(setOf("enx1"), legacy),
        )
    }

    @Test
    fun findingAnAdapterDoesNotConfirmLinkOrTethering() {
        val snapshot = NetworkSnapshot(
            usbHost = true,
            usbAdapters = listOf(UsbEthernetAdapter("Adapter", "0BDA:8153", "Realtek RTL8153", emptySet())),
            internet = InternetState.Validated,
        )
        assertEquals(EthernetStatus.Unknown, snapshot.ethernetStatus)
        assertEquals(
            listOf(CheckResult.Passed, CheckResult.Passed, CheckResult.Unknown, CheckResult.Unknown,
                CheckResult.Passed, CheckResult.Unknown, CheckResult.Unknown, CheckResult.Unknown),
            snapshot.ethernetDiagnostics().map { it.result },
        )
    }

    @Test
    fun lackOfAndroidInternetDoesNotEraseObservedTethering() {
        val snapshot = NetworkSnapshot(
            internet = InternetState.Disconnected,
            ethernet = listOf(EthernetInterface("eth0", carrier = true)),
            tethering = TetheringState.Inactive,
        )
        assertEquals(EthernetStatus.NoInternet, snapshot.ethernetStatus)
        assertEquals(
            EthernetStatus.Active,
            snapshot.copy(tethering = TetheringState.Active(setOf("eth0"))).ethernetStatus,
        )
    }

    @Test
    fun statusDistinguishesMissingAdapterCableAndUnknownTethering() {
        val connected = NetworkSnapshot(usbAdapters = emptyList(), usbHost = true, internet = InternetState.Validated)
        assertEquals(EthernetStatus.AwaitingAdapter, connected.ethernetStatus)
        val wired = connected.copy(ethernet = listOf(EthernetInterface("eth0", carrier = false)))
        assertEquals(EthernetStatus.CableDisconnected, wired.ethernetStatus)
        assertEquals(EthernetStatus.Unknown, wired.copy(ethernet = listOf(EthernetInterface("eth0"))).ethernetStatus)
        assertEquals(
            EthernetStatus.Inactive,
            wired.copy(ethernet = listOf(EthernetInterface("eth0", carrier = true)),
                tethering = TetheringState.Inactive).ethernetStatus,
        )
    }

    @Test
    fun softwareRestrictionAndAbsentHostHaveSeparateReasons() {
        assertEquals(EthernetStatus.Blocked, NetworkSnapshot(tetheringRestricted = true).ethernetStatus)
        assertEquals(EthernetStatus.UnsupportedUsb, NetworkSnapshot(usbHost = false).ethernetStatus)
    }

    @Test
    fun carrierLossDoesNotMakeARegisteredTetherActive() {
        val state = NetworkSnapshot(tethering = TetheringState.Active(setOf("eth0")),
            ethernet = listOf(EthernetInterface("eth0", carrier = false)))
        assertEquals(EthernetStatus.CableDisconnected, state.ethernetStatus)
        assertEquals(EthernetStatus.Active, state.copy(ethernet = emptyList()).ethernetStatus)
    }

    @Test
    fun sessionTimeRequiresAnObservedTransitionOnTheSameInterface() {
        val active = TetheringState.Active(setOf("eth0"))
        assertNull(tetheringStartTime(TetheringState.Unknown, active, null, 10))
        assertEquals(20L, tetheringStartTime(TetheringState.Inactive, active, null, 20))
        assertEquals(20L, tetheringStartTime(active, active, 20, 30))
        assertNull(tetheringStartTime(active, TetheringState.Active(setOf("eth1")), 20, 30))
    }

    @Test
    fun adapterIdentificationAcceptsKnownChipsetsAndEthernetDescriptorsOnly() {
        assertEquals("Realtek RTL8153", ethernetChipset(0x0bda, 0x8153))
        assertNull(ethernetChipset(0x0bda, 0x9999))
        assertEquals(true, isUsbEthernetDescriptor(2, 6))
        assertEquals(true, isUsbEthernetDescriptor(2, 13))
        assertEquals(false, isUsbEthernetDescriptor(2, 2))
        assertEquals(false, isUsbEthernetDescriptor(255, 6))
    }
}
