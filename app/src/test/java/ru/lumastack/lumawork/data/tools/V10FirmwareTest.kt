package ru.lumastack.lumawork.data.tools

import java.io.ByteArrayOutputStream
import java.io.File
import java.time.LocalDateTime
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class V10FirmwareTest {
    private class Wire(val input: ByteArray, var retry: Boolean = false) : V10Wire {
        val sent = ByteArrayOutputStream()
        var offset = 0
        override fun write(bytes: ByteArray) = sent.write(bytes)
        override fun read(timeout: Int): ByteArray {
            if (retry) {
                retry = false
                return byteArrayOf()
            }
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

    @Test fun wrongModeStopsBeforeAnyWriteCommand() = runBlocking {
        for (stage in V10Stage.entries) {
            val wire = Wire(byteArrayOf(0x52, if (stage == V10Stage.Vos) 0x11 else 0x10))
            val result = runCatching { V10Session(wire, { _, _ -> }, {}).install(stage, emptyList()) }
            assertTrue(result.isFailure)
            assertArrayEquals(byteArrayOf(0x4f, 0x51, 0x54), wire.sent.toByteArray())
        }
    }

    @Test fun missingOrCorruptAckStopsBeforeErase() = runBlocking {
        for (reply in listOf("", "020080a500010025", "020080a500010125")) {
            val wire = Wire(("521152" + reply).chunked(2).map { it.toInt(16).toByte() }.toByteArray())
            val result = runCatching { V10Session(wire, { _, _ -> }, {}).install(V10Stage.Boot, emptyList()) }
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
            val wire = Wire(stream(0x81), retry = stage != V10Stage.Vos)
            val time = if (stage == V10Stage.Boot) "22:14:25" else "22:16:07"
            val session = V10Session(wire, { _, _ -> }, {}, { LocalDateTime.parse("2026-12-23T$time") })
            session.install(stage, pkg[stage])
            assertEquals(wire.input.size, wire.offset)
            assertArrayEquals(stream(1), wire.sent.toByteArray())
        }
    }
}
