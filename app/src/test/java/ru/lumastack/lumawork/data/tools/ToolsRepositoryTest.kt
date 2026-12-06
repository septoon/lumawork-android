package ru.lumastack.lumawork.data.tools

import java.io.ByteArrayInputStream
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class ToolsRepositoryTest {
    private val files = TestFiles()
    private val store = TestToolsStore()
    private fun repository() = ToolsRepository(files, store) { 100L }

    @Test fun `MTK inspection stays diagnostic and preserves owner and local binding across reentry`() = runBlocking {
        val result = MtkInstallState(owner = "owner", operationId = "mtk-inspection", phase = MtkInstallPhase.Inspected,
            detail = "SoC 0717; модель не подтверждена; eMMC не изменялась", packageHash = "hash", updatedAt = 123)
        repository().recordMtkInspection("owner", result)
        repository().bindRequest("owner", result.operationId, ToolRequestRef("sys", "INC123"))
        repository().recordMtkInspection("owner", result)
        val history = repository().refresh("owner").snapshot.history
        assertEquals(1, history.size)
        assertEquals(ToolsEventKind.Diagnostic, history.single().kind)
        assertEquals("INC123", history.single().request?.number)
        assertTrue(history.single().detail.contains("SHA-256 комплекта: hash"))
        assertTrue(repository().refresh("other").snapshot.history.isEmpty())
        assertTrue(runCatching { repository().recordMtkInspection("other", result) }.isFailure)
    }

    @Test fun `selection restores by stable FTP id after process restart`() = runBlocking {
        val selected = repository().select("owner", "ftp-id")
        val restored = repository().refresh("owner")
        assertEquals(selected, restored.snapshot.selection)
        assertEquals("ftp-id", selected.file.id)
        assertEquals(64, selected.sha256.length)
        assertEquals(100L, selected.selectedAt)
        assertTrue(restored.snapshot.history.any { it.kind == ToolsEventKind.HashVerified })
    }
    @Test fun `new valid choice replaces previous but failed choice preserves it`() = runBlocking {
        repository().select("owner", "ftp-id")
        files.entries += files.entries.single().copy(id = "second")
        repository().select("owner", "second")
        assertEquals("second", repository().refresh("owner").snapshot.selection?.file?.id)
        assertTrue(runCatching { repository().select("owner", "missing") }.isFailure)
        assertEquals("second", repository().refresh("owner").snapshot.selection?.file?.id)
    }
    @Test fun `deletion invalidates saved choice without deleting FTP data`() = runBlocking {
        repository().select("owner", "ftp-id"); files.entries = emptyList()
        val result = repository().refresh("owner")
        assertNull(result.snapshot.selection)
        assertNotNull(result.notice)
        assertTrue(result.snapshot.history.any { it.kind == ToolsEventKind.SelectionInvalidated })
    }
    @Test fun `same size and date cannot hide modified content`() = runBlocking {
        repository().select("owner", "ftp-id"); files.bytes = "evil".toByteArray()
        val result = repository().refresh("owner")
        assertNull(result.snapshot.selection)
        assertTrue(result.notice!!.contains("измен"))
    }
    @Test fun `changed size date or locator invalidates saved choice`() = runBlocking {
        for (changed in listOf(files.entries.single().copy(size = 5), files.entries.single().copy(modifiedAt = 2),
            files.entries.single().copy(locator = "file:///moved"))) {
            files.entries = listOf(LocalToolFile("ftp-id", "update.zip", 4, 1, 1, "file:///managed"))
            repository().select("owner", "ftp-id"); files.entries = listOf(changed)
            assertNull(repository().refresh("owner").snapshot.selection)
        }
    }
    @Test fun `unreadable or revoked source clears saved choice`() = runBlocking {
        for (failure in listOf(SecurityException("revoked URI"), IOException("unavailable URI"))) {
            files.failure = null; repository().select("owner", "ftp-id"); files.failure = failure
            assertNull(repository().refresh("owner").snapshot.selection)
        }
    }
    @Test fun `partial FTP download cannot be selected`() = runBlocking {
        files.entries = listOf(files.entries.single().copy(downloading = true))
        assertTrue(runCatching { repository().select("owner", "ftp-id") }.isFailure)
        assertNull(store.values["owner"]?.selection)
    }
    @Test fun `unavailable FTP storage invalidates selection and resets selected operation`() = runBlocking {
        repository().select("owner", "ftp-id")
        files.listFailure = SecurityException("storage revoked")
        val result = repository().refresh("owner")
        assertNull(result.snapshot.selection)
        assertEquals(UpdatePhase.Idle, result.snapshot.operation.phase)
        assertNotNull(result.notice)
    }
    @Test fun `manual reset clears selected operation state`() = runBlocking {
        repository().select("owner", "ftp-id")
        repository().clearSelection("owner")
        val result = repository().refresh("owner")
        assertNull(result.snapshot.selection)
        assertEquals(UpdatePhase.Idle, result.snapshot.operation.phase)
    }
    @Test fun `actual byte count must match metadata`() = runBlocking {
        files.bytes = byteArrayOf(1)
        assertTrue(runCatching { repository().select("owner", "ftp-id") }.isFailure)
    }
    @Test fun `selection and history are isolated by account`() = runBlocking {
        repository().select("owner", "ftp-id")
        assertNull(repository().refresh("other").snapshot.selection)
        assertTrue(repository().refresh("other").snapshot.history.isEmpty())
    }
    @Test fun `saved selection never grants compatibility to another terminal`() = runBlocking {
        repository().select("owner", "ftp-id")
        for (device in listOf("p8", "mf960", "unknown")) {
            assertFalse(repository().checkForTransfer("owner", "ftp-id", device).canTransfer)
        }
        assertEquals("ftp-id", repository().refresh("owner").snapshot.selection?.file?.id)
    }
    @Test fun `restart interrupts active copying and never resumes USB automatically`() = runBlocking {
        store.values["owner"] = ToolsSnapshot(operation = UpdateOperation(UpdatePhase.Transferring, "dev", 100, 25))
        val result = repository().refresh("owner")
        assertEquals(UpdatePhase.Interrupted, result.snapshot.operation.phase)
        assertFalse(result.snapshot.operation.canDisconnect)
    }
    @Test fun `mtk write and manual boot confirmation remain separate account scoped facts`() = runBlocking {
        val written=MtkInstallState(owner="owner",operationId="p8-write",phase=MtkInstallPhase.WriteComplete,detail=MTK_WRITE_SUCCESS,packageHash="verified",updatedAt=100)
        repository().recordMtkInspection("owner",written)
        var events=repository().refresh("owner").snapshot.history
        assertEquals(ToolsEventKind.InstallationWritten,events.single().kind)
        repository().recordMtkInspection("owner",written.copy(bootConfirmedAt=200,updatedAt=200))
        repository().recordMtkInspection("owner",written.copy(bootConfirmedAt=200,updatedAt=200))
        events=repository().refresh("owner").snapshot.history
        assertEquals(2,events.size)
        assertEquals(setOf(ToolsEventKind.InstallationWritten,ToolsEventKind.InstallationConfirmed),events.map { it.kind }.toSet())
        assertTrue(repository().refresh("other").snapshot.history.isEmpty())
    }

    @Test fun `legacy write and boot confirmation appear under one firmware operation`() = runBlocking {
        store.values["owner"] = ToolsSnapshot(history = listOf(
            ToolsEvent("p8:boot", 300, ToolsEventKind.InstallationConfirmed,
                "UniTodi P8 · инженер подтвердил самостоятельную загрузку терминала."),
            ToolsEvent("usb", 250, ToolsEventKind.Diagnostic,
                "UniTodi P8 · Preloader · Inspected. USB доступен."),
            ToolsEvent("p8", 200, ToolsEventKind.InstallationWritten,
                "UniTodi P8 · Firmware Upgrade · WriteComplete. Запись завершена.\n" +
                    "Предыдущий сбой GET_LINE_CODING; файл /data/user/0/app/no_backup/id\n" +
                    "fingerprint: private-emmc-id\nПодтверждённые этапы: boot-header"),
            ToolsEvent("pax", 100, ToolsEventKind.Interrupted, "PAX S210 · OS + APP · Ожидание S210. Связь прервана."),
            ToolsEvent("d270", 90, ToolsEventKind.Interrupted, "PAX D270 · Передача Nuxiums. Связь прервана."),
        ))
        val snapshot = repository().refresh("owner").snapshot
        val entries = snapshot.firmwareHistory()
        assertEquals(listOf("UniTodi P8", "PAX S210", "PAX D270"), entries.map { it.model })
        assertEquals(200L, entries.first().resultTime)
        assertEquals(300L, entries.first().bootConfirmation?.time)
        assertNull(entries.first().startedAt)
        assertEquals(listOf("usb"), snapshot.nonFirmwareHistory().map { it.id })
        val text = entries.first().shareText { it.toString() }
        assertTrue(text.contains("GET_LINE_CODING"))
        assertTrue(text.contains("boot-header"))
        assertFalse(text.contains("private-emmc-id"))
        assertFalse(text.contains("/data/user"))
    }

    @Test fun `deleted firmware and later boot confirmation cannot return after repository recreation`() = runBlocking {
        val written = MtkInstallState(owner = "owner", operationId = "p8", phase = MtkInstallPhase.WriteComplete,
            detail = MTK_WRITE_SUCCESS, updatedAt = 200)
        val other = PaxInstallState(owner = "owner", operationId = "pax", phase = PaxInstallPhase.Complete,
            model = PaxModel.S210, startedAt = 110, updatedAt = 180)
        repository().recordMtkInspection("owner", written.copy(bootConfirmedAt = 250))
        repository().recordInstallation("owner", other)
        repository().record("owner", ToolsEventKind.UsbAttached, "Подключён USB")
        repository().deleteFirmwareHistory("owner", "p8")
        repository().recordMtkInspection("owner", written.copy(bootConfirmedAt = 300))
        val snapshot = repository().refresh("owner").snapshot
        assertEquals(listOf("pax"), snapshot.firmwareHistory().map { it.id })
        assertEquals(listOf(ToolsEventKind.UsbAttached), snapshot.nonFirmwareHistory().map { it.kind })
    }

    @Test fun `history groups by local start day with result day fallback for legacy logs`() {
        fun millis(value: String) = Instant.parse(value).toEpochMilli()
        val beforeMidnight = ToolsEvent("started", millis("2026-11-17T21:04:00Z"), ToolsEventKind.InstallationWritten,
            "Операция завершена", firmware = FirmwareHistoryInfo("UniTodi P8", "Firmware Upgrade", millis("2026-11-17T20:58:00Z")))
        val legacy = ToolsEvent("legacy", millis("2026-11-17T21:03:00Z"), ToolsEventKind.InstallationWritten,
            "UniTodi P8 · Firmware Upgrade · WriteComplete")
        val groups = ToolsSnapshot(history = listOf(beforeMidnight, legacy)).firmwareHistory()
            .groupHistoryByDay(ZoneId.of("Europe/Moscow")) { it.historyTime }
        assertEquals(listOf(LocalDate.of(2026, 11, 18), LocalDate.of(2026, 11, 17)), groups.keys.toList())
        assertEquals(listOf("legacy", "started"), groups.values.flatten().map { it.id })
    }

    @Test fun `shared log uses recorded operation start and excludes local references and failure details`() = runBlocking {
        val installation = PaxInstallState(owner = "owner", operationId = "private-operation-id",
            model = PaxModel.D230, phase = PaxInstallPhase.Failed, deviceFingerprint = "private-device-id",
            detail = "Private raw diagnostic reply", startedAt = 100, updatedAt = 300,
            firmwareLog = listOf(FirmwareLogEntry(100, "Подготовка операции"), FirmwareLogEntry(200, "Передача ОС")))
        repository().recordInstallation("owner", installation)
        repository().bindRequest("owner", installation.operationId, ToolRequestRef("private-request-id", "INC123"))
        val entry = repository().refresh("owner").snapshot.firmwareHistory().single()
        assertEquals(100L, entry.startedAt)
        assertEquals(300L, entry.resultTime)
        val text = entry.shareText { it.toString() }
        assertTrue(text.contains("PAX D230"))
        assertTrue(text.contains("Начало операции: 100"))
        assertTrue(text.indexOf("Подготовка операции") in 0 until text.indexOf("Передача ОС"))
        for (privateValue in listOf("private-operation-id", "private-device-id", "private-request-id", "INC123", "Private raw diagnostic reply")) {
            assertFalse(text.contains(privateValue))
        }
    }
    @Test fun `history binding preserves real SimpleOne identifiers locally`() = runBlocking {
        repository().select("owner", "ftp-id")
        val event = repository().refresh("owner").snapshot.history.first()
        repository().bindRequest("owner", event.id, ToolRequestRef("sys123", "INC123"))
        assertEquals("sys123", repository().refresh("owner").snapshot.history.first().request?.sysId)
        assertTrue(repository().refresh("other").snapshot.history.isEmpty())
    }
    @Test fun `installation result is recorded once across route reentry and keeps local binding`() = runBlocking {
        val installation = PaxInstallState(owner = "owner", phase = PaxInstallPhase.Complete, step = PaxFirmwareStep.Complete,
            detail = "Versions confirmed", operationId = "installation-id", updatedAt = 123)
        repository().recordInstallation("owner", installation)
        repository().bindRequest("owner", "installation-id", ToolRequestRef("sys123", "INC123"))
        repository().recordInstallation("owner", installation)
        val history = repository().refresh("owner").snapshot.history
        assertEquals(1, history.size)
        assertEquals(ToolsEventKind.InstallationConfirmed, history.single().kind)
        assertEquals("INC123", history.single().request?.number)
        assertTrue(runCatching { repository().recordInstallation("other", installation) }.isFailure)
        assertTrue(repository().refresh("other").snapshot.history.isEmpty())
    }
    @Test fun `pinpad writing result is distinct from verified installation and keeps actual model`() = runBlocking {
        val installation = PaxInstallState(owner = "owner", phase = PaxInstallPhase.Complete, model = PaxModel.S210,
            detail = "Writing 100%; check APP version after Cancel", operationId = "pinpad-result", updatedAt = 123)
        repository().recordInstallation("owner", installation)
        val event = repository().refresh("owner").snapshot.history.single()
        assertEquals(ToolsEventKind.InstallationWritten, event.kind)
        assertTrue(event.detail.startsWith("PAX S210"))
        assertFalse(event.detail.contains("D270"))
    }
    @Test fun `running or interrupted installation never appears as confirmed`() = runBlocking {
        val installation = PaxInstallState(owner = "owner", phase = PaxInstallPhase.Running, operationId = "installation-id")
        repository().recordInstallation("owner", installation)
        assertTrue(repository().refresh("owner").snapshot.history.isEmpty())
        repository().recordInstallation("owner", installation.copy(phase = PaxInstallPhase.Interrupted))
        assertEquals(ToolsEventKind.Interrupted, repository().refresh("owner").snapshot.history.single().kind)
    }
}
private class TestToolsStore : ToolsStore {
    val values = mutableMapOf<String, ToolsSnapshot>()
    override suspend fun read(owner: String): ToolsSnapshot = values[owner]?.let { Json.decodeFromString<ToolsSnapshot>(Json.encodeToString(it)) } ?: ToolsSnapshot()
    override suspend fun write(owner: String, snapshot: ToolsSnapshot) { values[owner] = snapshot }
}
private class TestFiles : LocalToolFiles {
    var entries = listOf(LocalToolFile("ftp-id", "update.zip", 4, 1, 1, "file:///managed"))
    var bytes = "good".toByteArray()
    var failure: Exception? = null
    var listFailure: Exception? = null
    override suspend fun list(owner: String) = listFailure?.let { throw it } ?: entries
    override suspend fun open(owner: String, id: String) = failure?.let { throw it } ?: ByteArrayInputStream(bytes)
}
