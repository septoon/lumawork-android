package ru.lumastack.lumawork.data.tools

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class FirmwareHistoryStore(private val store: ToolsStore) {
    suspend fun recordInstallation(owner: String, installation: PaxInstallState) {
        require(installation.owner == owner)
        val kind = when (installation.phase) {
            PaxInstallPhase.Complete -> if (installation.model == PaxModel.S210) ToolsEventKind.InstallationWritten else ToolsEventKind.InstallationConfirmed
            PaxInstallPhase.Interrupted -> ToolsEventKind.Interrupted
            PaxInstallPhase.Failed -> ToolsEventKind.InstallationUnknown
            else -> return
        }
        val model = installation.model
        val mode = installation.mode.titleFor(model)
        val step = installation.step?.titleFor(model) ?: "Подготовка"
        val info = FirmwareHistoryInfo(model.title, mode, installation.startedAt.takeIf { it > 0 }, installation.firmwareLog)
        record(owner, ToolsEvent(installation.operationId, installation.updatedAt, kind,
            "${model.title} · $mode · $step. ${installation.detail}", firmware = info))
    }

    suspend fun recordMtkInspection(owner: String, inspection: MtkInstallState) {
        require(inspection.owner == owner)
        val kind = when (inspection.phase) {
            MtkInstallPhase.WriteComplete -> ToolsEventKind.InstallationWritten
            MtkInstallPhase.RecoveryRequired -> ToolsEventKind.InstallationUnknown
            MtkInstallPhase.Interrupted -> ToolsEventKind.Interrupted
            MtkInstallPhase.Failed, MtkInstallPhase.Inspected, MtkInstallPhase.AgentInspected -> ToolsEventKind.Diagnostic
            else -> return
        }
        val info = inspection.firmwareHistoryInfo()
        val mode = info?.mode ?: if (inspection.agentStarted) "Агент в RAM" else "Preloader"
        val detail = buildString {
            append("UniTodi P8 · $mode · ${inspection.phase}. ${inspection.detail}")
            inspection.packageHash?.let { append("\nПрофиль: ${MTK_P8_PROFILE.id}\nSHA-256 комплекта: $it") }
            if (inspection.confirmedActions.isNotEmpty()) {
                append(inspection.confirmedActions.joinToString(", ", prefix = "\nПодтверждённые этапы: "))
            }
        }
        val bootConfirmation = inspection.bootConfirmedAt?.takeIf { inspection.phase == MtkInstallPhase.WriteComplete }
            ?.let(inspection::bootHistoryEvent)
        record(owner, ToolsEvent(inspection.operationId, inspection.updatedAt, kind, detail, firmware = info), bootConfirmation)
    }

    suspend fun recordV10(owner: String, event: ToolsEvent) = update(owner) { snapshot ->
        if (event.id in snapshot.deletedFirmwareOperations) return@update snapshot
        val history = listOf(event) + snapshot.history.filterNot { it.id == event.id }
        snapshot.copy(history = history.take(500))
    }

    suspend fun delete(owner: String, operationId: String): Boolean = update(owner) { snapshot ->
        val kept = snapshot.history.filterNot { it.firmwareInfo() != null && it.firmwareOperationId() == operationId }
        if (kept.size == snapshot.history.size) snapshot else snapshot.copy(
            history = kept, deletedFirmwareOperations = snapshot.deletedFirmwareOperations + operationId,
        )
    }

    private suspend fun record(owner: String, result: ToolsEvent, bootConfirmation: ToolsEvent? = null) {
        if (result.id.isBlank()) return
        update(owner) { snapshot ->
            if (result.id in snapshot.deletedFirmwareOperations) return@update snapshot
            val existing = snapshot.history.firstOrNull { it.id == result.id }
            var history = snapshot.history
            if (existing == null) {
                history = listOf(result) + history
            } else if (existing.firmware == null && result.firmware != null) {
                // Enrich a legacy result if its journal still exists. Retain its outcome, time and local binding.
                history = history.map { if (it.id == result.id) it.copy(firmware = result.firmware) else it }
            }
            if (bootConfirmation != null && history.none { it.id == bootConfirmation.id }) history = listOf(bootConfirmation) + history
            snapshot.copy(history = history.take(500))
        }
    }

    private suspend fun update(owner: String, transform: (ToolsSnapshot) -> ToolsSnapshot): Boolean =
        withContext(Dispatchers.IO) {
            require(owner.isNotBlank())
            toolsStoreMutex.withLock {
                val before = store.read(owner)
                val after = transform(before)
                if (after == before) return@withLock false
                store.write(owner, after)
                true
            }
        }
}
