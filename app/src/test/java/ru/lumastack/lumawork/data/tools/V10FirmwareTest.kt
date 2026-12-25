package ru.lumastack.lumawork.data.tools

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.time.LocalDateTime
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class V10FirmwareTest {
    @Test fun reconnectAndCompletionDialogsRequireConfirmedWritesAndCloseOnAcknowledgement() {
        val result = V10Progress("owner", "attempt", V10Stage.App, "usb", "OK", active = false, written = true)
        assertTrue(result.awaitingConfirmation)
        val boot = result.copy(stage = V10Stage.Boot)
        assertTrue(boot.awaitingConfirmation)
        assertFalse(boot.complete)
        assertFalse(boot.copy(written = false).awaitingConfirmation)
        assertFalse(boot.copy(active = true).awaitingConfirmation)
        assertFalse(boot.copy(acknowledged = true).awaitingConfirmation)
        val vos = result.copy(stage = V10Stage.Vos)
        assertTrue(vos.awaitingConfirmation)
        assertFalse(vos.copy(active = true).awaitingConfirmation)
        assertFalse(vos.copy(written = false).awaitingConfirmation)
        assertFalse(vos.copy(acknowledged = true).awaitingConfirmation)
        assertFalse(vos.copy(acknowledged = true).complete)
        assertFalse(result.copy(active = true).awaitingConfirmation)
        assertFalse(result.copy(written = false).awaitingConfirmation)
        assertFalse(result.copy(acknowledged = true).awaitingConfirmation)
        assertTrue(result.copy(acknowledged = true).complete)
    }

    private class Wire(val input: ByteArray, var retry: Boolean = false, val packets: Iterator<ByteArray>? = null) : V10Wire {
        val sent = ByteArrayOutputStream()
        var offset = 0
        override fun write(bytes: ByteArray) = sent.write(bytes)
        override fun read(timeout: Int): ByteArray? {
            if (retry) {
                retry = false
                return null
            }
            if (packets != null) return packets.next().also { offset += it.size }
            if (offset == input.size) return null
            val end = minOf(offset + 1 + offset % 17, input.size)
            return input.copyOfRange(offset, end).also { offset = end }
        }
    }

    private fun archive(files: Map<String, ByteArray>): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            files.forEach { (name, data) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(data)
                zip.closeEntry()
            }
        }
        return bytes.toByteArray()
    }

    @Test fun rejectsMissingAndAlteredImages() {
        val boot = V10Stage.Boot
        for (files in listOf(emptyMap(), mapOf(boot.file to ByteArray(boot.size)))) {
            val result = runCatching { V10Firmware.unpack(archive(files).inputStream()) }
            assertTrue(result.exceptionOrNull() is IllegalArgumentException)
        }
    }

    @Test fun silentVosLogsBothProbesBeforeAnyDataIsSent() = runBlocking {
        val wire = Wire(byteArrayOf())
        val trace = mutableListOf<String>()
        val session = V10Session(wire, { _, _, _ -> }, {}, trace = { trace.add(it) })
        val result = runCatching { session.install(V10Stage.Vos, List(82) { byteArrayOf(1) }) }
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("оба запроса"))
        assertArrayEquals(byteArrayOf(0x4f, 0x51, 0x51), wire.sent.toByteArray())
        assertTrue(trace.any { "1/2" in it && "430 мс" in it })
        assertTrue(trace.any { "2/2" in it && "5000 мс" in it })
        assertEquals(2, trace.count { "нет ответа" in it })
        assertTrue("подтверждено блоков 0/82" in trace.last())
        val info = FirmwareHistoryInfo("UniTodi V10", V10Stage.Vos.title, 1, trace.map { FirmwareLogEntry(1, it) })
        val shared = FirmwareHistoryRecord("test", info, null, null).shareText { it.toString() }
        assertTrue("0x51" in shared && "0x52" in shared && "0/82" in shared)
    }

    @Test fun lostBlockResponseDoesNotCountUnconfirmedData() = runBlocking {
        val wire = Wire(byteArrayOf(0x52, 0x10, 0x52, 6, 2, 0xe3.toByte(), 0, 0, 0xe3.toByte()))
        val trace = mutableListOf<String>()
        val session = V10Session(wire, { _, _, _ -> }, {}, trace = { trace.add(it) })
        val result = runCatching { session.install(V10Stage.Vos, List(2) { byteArrayOf(1) }) }
        assertTrue(result.isFailure)
        assertTrue(trace.any { "Режим загрузчика · IN 0x10" in it })
        assertTrue("0xE3" in trace.last() && "подтверждено блоков 1/2" in trace.last())
    }

    @Test fun wrongModeStopsBeforeAnyWriteCommand() = runBlocking {
        for (stage in V10Stage.entries) {
            val wire = Wire(byteArrayOf(0x52, if (stage == V10Stage.Vos) 0x11 else 0x10))
            val result = runCatching { V10Session(wire, { _, _, _ -> }, {}).install(stage, emptyList()) }
            assertTrue(result.isFailure)
            assertArrayEquals(byteArrayOf(0x4f, 0x51, 0x54), wire.sent.toByteArray())
        }
    }

    @Test fun missingOrCorruptAckStopsBeforeErase() = runBlocking {
        for (reply in listOf("", "020080a500010025", "020080a500010125")) {
            val wire = Wire(("521152" + reply).chunked(2).map { it.toInt(16).toByte() }.toByteArray())
            val result = runCatching { V10Session(wire, { _, _, _ -> }, {}).install(V10Stage.Boot, emptyList()) }
            assertTrue(result.isFailure)
            assertEquals(5 + 14, wire.sent.size())
        }
    }

    @Test fun checkpointsKeepEachAttemptAndItsShareableFailure() = runBlocking {
        val store = object : ToolsStore {
            var snapshot = ToolsSnapshot()
            override suspend fun read(owner: String) = snapshot
            override suspend fun write(owner: String, snapshot: ToolsSnapshot) { this.snapshot = snapshot }
        }
        val history = FirmwareHistoryStore(store)
        val info = FirmwareHistoryInfo("UniTodi V10", V10Stage.Vos.title, 1,
            listOf(FirmwareLogEntry(1, "E3 · блок 37/82"), FirmwareLogEntry(2, "Тайм-аут USB")))
        val event = ToolsEvent("first", 2, ToolsEventKind.Interrupted, "", firmware = info)
        history.recordV10("owner", event)
        history.recordV10("owner", event.copy(kind = ToolsEventKind.InstallationUnknown))
        history.recordV10("owner", event.copy(id = "second"))
        val records = store.snapshot.firmwareHistory()
        assertEquals(2, records.size)
        val first = records.single { it.id == "first" }
        assertEquals(ToolsEventKind.InstallationUnknown, first.result?.kind)
        val text = first.shareText { it.toString() }
        assertTrue(text.contains("37/82") && text.contains("Тайм-аут USB"))
    }

    @Test fun libraryRetainsMultipleZipsAndLastChoiceAcrossRestarts() {
        val folder = System.getenv("V10_CAPTURE_DIR")?.let(::File)
        assumeTrue("Set V10_CAPTURE_DIR for private reference data", folder?.isDirectory == true)
        val source = File(requireNotNull(folder), V10_ZIP.removeSuffix(".zip"))
        val files = V10Stage.entries.associate { it.file to File(source, it.file).readBytes() }
        val first = archive(files)
        val second = archive(files.mapKeys { "V10/${it.key}" })
        val root = Files.createTempDirectory("v10-library").toFile()
        try {
            val library = V10FirmwareLibrary(root)
            val one = library.importZip(first.inputStream(), V10_ZIP, "$V10_FTP/$V10_ZIP") {}.first
            val two = library.importZip(second.inputStream(), "local.zip", null) {}.first
            assertEquals(2, two.archives.size)
            assertEquals("local.zip", two.current?.name)
            assertEquals("00.00.27", two.current?.version)
            assertNotEquals(one.selected, two.selected)
            val restored = V10FirmwareLibrary(root)
            assertEquals(two, restored.read())
            val (selected, firmware) = restored.select(requireNotNull(one.selected)) {}
            assertTrue(selected.verified(firmware.app))
            assertEquals(one.current, library.read().current)
            val duplicate = restored.importZip(first.inputStream(), V10_ZIP, null) {}.first
            assertEquals(2, duplicate.archives.size)
            assertEquals(one.current, duplicate.current)
            assertTrue(runCatching { library.importZip(byteArrayOf(1).inputStream(), "bad.zip", null) {} }.isFailure)
            File(root, "${two.selected}.zip").writeBytes(first)
            assertTrue(runCatching { library.select(requireNotNull(two.selected)) {} }.isFailure)
            assertEquals(duplicate, library.read())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun pickerLocksDuringFlashAndBetweenStages() {
        val state = ru.lumastack.lumawork.ui.tools.V10UiState()
        val progress = V10Progress("owner", "id", V10Stage.Boot, "usb", "Запись")
        assertTrue(state.canChange)
        assertFalse(state.copy(loading = true).canChange)
        assertFalse(state.copy(progress = progress).canChange)
        assertFalse(state.copy(stage = V10Stage.Vos).canChange)
        assertFalse(state.copy(stage = V10Stage.App).canChange)
        val done = progress.copy(stage = V10Stage.App, written = true, active = false)
        assertTrue(state.copy(stage = V10Stage.App, progress = done).canChange)
    }

    @Test fun allThreeStagesMatchDownloadToolWithFragmentedReplies() = runBlocking {
        val folder = System.getenv("V10_CAPTURE_DIR")?.let(::File)
        assumeTrue("Set V10_CAPTURE_DIR for private reference data", folder?.isDirectory == true)
        val root = requireNotNull(folder)
        val files = File(root, V10_ZIP.removeSuffix(".zip")).listFiles()!!.filter { it.isFile }
        val pkg = V10Firmware.unpack(archive(files.associate { "V10/${it.name}" to it.readBytes() }).inputStream())
        val packets = UsbCapture.packets(root.listFiles()!!.single { it.extension == "pcapng" }.readBytes())
        for ((stage, address) in V10Stage.entries.zip(listOf(5, 7, 8))) {
            fun stream(endpoint: Int) = ByteArrayOutputStream().apply {
                packets.filter { it.device.second == address && it.transfer == 3 && it.endpoint == endpoint }
                    .forEach { write(it.payload) }
            }.toByteArray()
            val replies = packets.filter { it.device.second == address && it.transfer == 3 && it.endpoint == 0x81 && it.info and 1 == 1 }
                .map { it.payload }.dropWhile { it.isEmpty() }
            assertTrue(replies[1].isEmpty())
            val time = if (stage == V10Stage.Boot) "22:14:25" else "22:16:07"
            for (chunks in listOf(null, replies.iterator())) {
                val wire = Wire(stream(0x81), retry = stage != V10Stage.Vos, packets = chunks)
                val updates = mutableListOf<Pair<String, Int?>>()
                val trace = mutableListOf<String>()
                val session = V10Session(wire, { message, percent, _ -> updates.add(message to percent) },
                    {}, { LocalDateTime.parse("2026-12-23T$time") }, trace = { trace.add(it) })
                session.install(stage, pkg[stage])
                assertTrue(trace.last().endsWith("${pkg[stage].size}/${pkg[stage].size}"))
                assertEquals(wire.input.size, wire.offset)
                assertArrayEquals(stream(1), wire.sent.toByteArray())
                val target = if (stage == V10Stage.App) "APP" else "VOS"
                assertTrue("Стирание $target" to 5 in updates)
                assertTrue(updates.any { (name, value) -> name.startsWith("Загрузка $target") && value != null && value in 1..99 })
                if (stage == V10Stage.Vos) {
                    val flash = updates.filter { it.first == "Запись во внутреннюю Flash" }.map { it.second }
                    assertEquals(82, flash.size)
                    assertTrue(7 in flash)
                    assertEquals(100, flash.last())
                }
            }
        }
    }
}
