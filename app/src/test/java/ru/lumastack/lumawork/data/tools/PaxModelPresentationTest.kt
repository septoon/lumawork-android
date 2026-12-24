package ru.lumastack.lumawork.data.tools

import org.junit.Assert.*
import org.junit.Test

class PaxModelPresentationTest {
    @Test fun `D230 and Q25 show System Config instructions`() {
        for (model in listOf(PaxModel.D230, PaxModel.Q25)) {
            assertEquals("main menu → System Config → XCB Service → USB", model.xcbUsbMenuPath)
            assertEquals(listOf(
                "1. Выберите пункт System Config (пароль — 123456).",
                "2. Перейдите на следующую страницу меню стрелками вверх/вниз.",
                "3. Выберите пункт XCB Service.",
                "4. Выберите пункт USB.",
            ), model.xcbUsbConnectionInstructions.lines())
        }
        assertEquals("main menu → General → XCB service → USB", PaxModel.D270.xcbUsbMenuPath)
        assertEquals("На терминале: main menu → General → XCB service → USB. Оставайтесь в main menu.",
            PaxModel.D270.xcbUsbConnectionInstructions)
    }

    @Test fun `S210 offers only OS APP and combined operations`() {
        assertEquals(listOf(PaxInstallMode.Full, PaxInstallMode.Prolin, PaxInstallMode.MainApp), PaxModel.S210.availableModes)
        assertEquals(listOf("OS + APP", "OS", "APP"), PaxModel.S210.availableModes.map { it.titleFor(PaxModel.S210) })
        assertFalse(PaxModel.S210.availableModes.any { it == PaxInstallMode.RemoveMainApp })
        assertTrue(PaxInstallMode.entries.all { !it.titleFor(PaxModel.S210).contains("MAINAPP", true) })
        assertTrue(PaxFirmwareStep.entries.all { !it.titleFor(PaxModel.S210).contains("MAINAPP", true) })
    }
    @Test fun `XCB terminals retain all four operations and MAINAPP naming`() {
        for (model in listOf(PaxModel.D230, PaxModel.D270, PaxModel.Q25)) {
            assertEquals(PaxInstallMode.entries, model.availableModes)
            assertEquals("MAINAPP", PaxInstallMode.MainApp.titleFor(model))
            assertEquals("Удалить MAINAPP", PaxInstallMode.RemoveMainApp.titleFor(model))
        }
    }
}
