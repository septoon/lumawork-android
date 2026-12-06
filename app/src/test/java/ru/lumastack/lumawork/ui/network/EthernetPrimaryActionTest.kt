package ru.lumastack.lumawork.ui.network

import org.junit.Assert.assertEquals
import org.junit.Test
import ru.lumastack.lumawork.data.network.EthernetInterface
import ru.lumastack.lumawork.data.network.InternetState
import ru.lumastack.lumawork.data.network.NetworkSnapshot
import ru.lumastack.lumawork.data.network.NetworkTransport
import ru.lumastack.lumawork.data.network.TetheringState

class EthernetPrimaryActionTest {
    @Test
    fun offersSystemTetheringEvenWhenAndroidDoesNotProvideItsStatus() {
        assertEquals("Раздать интернет по кабелю", NetworkSnapshot(
            internet = InternetState.Validated,
            transport = NetworkTransport.Cellular,
        ).tetheringActionLabel())
    }

    @Test
    fun activeTetheringAndCableAreIndependent() {
        val snapshot = NetworkSnapshot(
            tethering = TetheringState.Active(setOf("eth0")),
            ethernet = listOf(EthernetInterface("eth0", carrier = false)),
        )
        assertEquals("Остановить раздачу в настройках", snapshot.tetheringActionLabel())
        assertEquals("Связи по кабелю нет", snapshot.cableLabel())
    }

    @Test
    fun ownerRestrictionUsesTheNeutralSettingsAction() {
        assertEquals("Открыть настройки Android", NetworkSnapshot(tetheringRestricted = true).tetheringActionLabel())
    }
}
