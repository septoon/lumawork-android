package ru.lumastack.lumawork.ui.requests

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MulticardCallTest {
    private fun settings(custom: Boolean = false): CallSettings {
        val file = if (custom) "/calls-custom.fixture" else "/calls-standard.fixture"
        val json = requireNotNull(javaClass.getResourceAsStream(file)).bufferedReader().use { it.readText() }
        return requireNotNull(CallSettings.decode(json))
    }

    @Test fun routes() {
        val request = "SUTSPROD-10001234"
        val terminal = "Y0123456,F0765432"
        assertEquals("88007007321,9,123456,1234,1", multicardNumber(terminal, request, CallRecipient.Merchant))
        assertEquals("88007007321,9,123456,1234,2", multicardNumber(terminal, request, CallRecipient.Coordinator))
        assertEquals("88007007321,9,000012,0003,1", multicardNumber("AB9000012", "SUTSPROD-10003", CallRecipient.Merchant))
        val standard = settings()
        val custom = settings(true)
        assertEquals(multicardNumber(terminal, request, CallRecipient.Merchant),
            multicardNumber(terminal, request, CallRecipient.Merchant, settings = standard))
        assertEquals(multicardNumber(terminal, request, CallRecipient.Coordinator),
            multicardNumber(terminal, request, CallRecipient.Coordinator, settings = standard))
        assertEquals("88007007321,,9;,12348007657,2",
            multicardNumber(terminal, request, CallRecipient.Coordinator, "install", settings = custom))
        assertNull(multicardNumber("Y0123456", request, CallRecipient.Coordinator, "install", settings = custom))
        assertEquals("88007007321,9,123456,1234,1",
            multicardNumber(terminal, request, CallRecipient.Merchant, "install", settings = custom))
        assertNull(CallSettings.decode("{}"))
        for (invalid in listOf("", "Y12345,123456", ",123456", "123-456", "123456X")) {
            assertNull(multicardNumber(invalid, request, CallRecipient.Merchant))
        }
        for (invalid in listOf("", "INC-123456", "SUTSPROD-123", "SUTSPROD-1234X")) {
            assertNull(multicardNumber("123456", invalid, CallRecipient.Merchant))
        }
    }
}
