package ru.lumastack.lumawork.data.tools

import java.time.Instant
import java.time.ZoneId
import kotlinx.serialization.Serializable

private const val P8_MODEL = "UniTodi P8"
private const val P8_UPGRADE = "Firmware Upgrade"
private const val BOOT_SUFFIX = ":boot"
private const val BOOT_CONFIRMED = "Инженер подтвердил самостоятельную загрузку терминала. Версия и платёжные операции автоматически не проверялись."
private val d270LegacySteps = setOf(
    "Подготовка", "Проверка терминала", "Передача Nuxiums", "Установка Nuxiums", "Ожидание PAX после перезагрузки",
    "Передача MAINAPP", "Установка MAINAPP", "Установка подтверждена",
)
private val privateFirmwareField = Regex(
    """(?iu)\b(?:deviceKey|deviceId|deviceFingerprint|operationId|fingerprint|owner|sys_?id|request|serial(?:\s+number)?|s/n|sn|cid|imei|mac|серийный номер|заявка SimpleOne)\b\s*[:=]\s*[^\n;·,]+""",
)
private val privateFirmwarePath = Regex("""(?i)(?:file://)?/(?:data|dev|storage|sdcard|mnt|Users)/[^\n;·,\]})]+""")
private val privateFirmwareId = Regex(
    """(?i)\b(?:[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}|(?:[0-9a-f]{2}:){5}[0-9a-f]{2}|[0-9a-f]{32,}|(?:INC|RITM|REQ)\d{3,})\b""",
)

@Serializable
data class FirmwareHistoryInfo(
    val model: String,
    val mode: String,
    val startedAt: Long? = null,
    val log: List<FirmwareLogEntry> = emptyList(),
)

internal data class FirmwareHistoryRecord(
    val id: String,
    val info: FirmwareHistoryInfo,
    val result: ToolsEvent?,
    val bootConfirmation: ToolsEvent?,
) {
    val model get() = info.model
    val startedAt get() = info.startedAt
    val resultTime get() = result?.time ?: bootConfirmation?.time ?: 0L
    val historyTime get() = startedAt ?: resultTime
    val resultLabel get() = when (val kind = result?.kind) {
        null -> "Загрузка подтверждена инженером"
        ToolsEventKind.Diagnostic -> "Прошивка завершилась ошибкой"
        else -> kind.title
    }

    fun shareText(formatTime: (Long) -> String): String = buildString {
        appendLine("LumaWork · Журнал прошивки")
        appendLine(model)
        appendLine("Режим: ${info.mode}")
        startedAt?.let { appendLine("Начало операции: ${formatTime(it)}") }
        if (resultTime > 0) appendLine("Время результата: ${formatTime(resultTime)}")
        appendLine("Результат: $resultLabel")
        if (startedAt == null || info.log.isEmpty()) {
            result?.detail?.historyResultDetail(info)?.sharedFirmwareDetail()
                ?.takeIf { it.isNotBlank() }?.let { appendLine(it) }
        }
        if (info.log.isNotEmpty()) {
            appendLine()
            info.log.forEach { entry ->
                val detail = entry.detail.sharedFirmwareDetail()
                if (detail.isNotBlank()) appendLine("${formatTime(entry.time)} · $detail")
            }
        }
        bootConfirmation?.let { appendLine("${formatTime(it.time)} · $BOOT_CONFIRMED") }
    }
}

internal fun String.historyResultDetail(info: FirmwareHistoryInfo): String =
    removePrefix("${info.model} · ").removePrefix("${info.mode} · ")

private fun String.sharedFirmwareDetail() = lineSequence()
    .filterNot { it.trimStart().startsWith("SHA-256 комплекта:") }
    .joinToString("\n") { line ->
        line.replace(privateFirmwareField, "[скрыто]").replace(privateFirmwarePath, "[скрыто]")
            .replace(privateFirmwareId, "[скрыто]")
    }

internal fun ToolsSnapshot.firmwareHistory(): List<FirmwareHistoryRecord> = history
    .mapNotNull { event -> event.firmwareInfo()?.let { event to it } }
    .groupBy { (event, _) -> event.firmwareOperationId() }
    .map { (id, entries) ->
        val primary = entries.firstOrNull { (event, _) -> !event.isFirmwareBootConfirmation() }
        val boot = entries.firstOrNull { (event, _) -> event.isFirmwareBootConfirmation() }
        FirmwareHistoryRecord(id, (primary ?: entries.first()).second, primary?.first, boot?.first)
    }
    .sortedByDescending { it.historyTime }

internal fun <T> List<T>.groupHistoryByDay(zone: ZoneId, time: (T) -> Long) = sortedByDescending(time).groupBy { entry ->
    time(entry).takeIf { it > 0 }?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() }
}

internal fun ToolsSnapshot.nonFirmwareHistory(): List<ToolsEvent> = history.filter { it.firmwareInfo() == null }

internal fun ToolsEvent.firmwareOperationId(): String = if (isFirmwareBootConfirmation()) id.removeSuffix(BOOT_SUFFIX) else id

internal fun ToolsEvent.firmwareInfo(): FirmwareHistoryInfo? {
    firmware?.let { return it }
    // Legacy result text starts with a fixed model/mode prefix. USB events may contain similar
    // words but carry their own kinds and do not stand for a firmware operation.
    val prefix = detail.split(" · ", limit = 3)
    val model = prefix.first()
    if (model == P8_MODEL && (isFirmwareBootConfirmation() || prefix.getOrNull(1) == P8_UPGRADE &&
            kind in setOf(ToolsEventKind.InstallationWritten, ToolsEventKind.InstallationUnknown, ToolsEventKind.Interrupted, ToolsEventKind.Diagnostic))) {
        return FirmwareHistoryInfo(model, P8_UPGRADE)
    }
    val pax = PaxModel.entries.firstOrNull { it.title == model } ?: return null
    if (kind !in setOf(ToolsEventKind.InstallationWritten, ToolsEventKind.InstallationConfirmed, ToolsEventKind.InstallationUnknown, ToolsEventKind.Interrupted)) return null
    val label = prefix.getOrNull(1) ?: return null
    val mode = pax.availableModes.firstOrNull { it.titleFor(pax) == label }
    if (mode != null) return FirmwareHistoryInfo(model, mode.titleFor(pax))
    // The first D270 release persisted only the last step, and exposed only a full cycle.
    val step = label.substringBefore('.')
    if (pax == PaxModel.D270 && (step in d270LegacySteps || PaxFirmwareStep.entries.any { it.title == step })) {
        return FirmwareHistoryInfo(model, PaxInstallMode.Full.titleFor(pax))
    }
    return null
}

private fun ToolsEvent.isFirmwareBootConfirmation() = id.endsWith(BOOT_SUFFIX) && kind == ToolsEventKind.InstallationConfirmed &&
    (firmware?.model == P8_MODEL || detail.startsWith("$P8_MODEL · инженер подтвердил самостоятельную загрузку терминала."))

internal fun MtkInstallState.firmwareHistoryInfo(): FirmwareHistoryInfo? =
    if (upgradeRequested || phase in listOf(MtkInstallPhase.WriteComplete, MtkInstallPhase.RecoveryRequired))
        FirmwareHistoryInfo(P8_MODEL, P8_UPGRADE, startedAt.takeIf { it > 0 }, firmwareLog)
    else null

internal fun MtkInstallState.bootHistoryEvent(time: Long) = ToolsEvent(
    "$operationId$BOOT_SUFFIX", time, ToolsEventKind.InstallationConfirmed,
    "$P8_MODEL · ${BOOT_CONFIRMED.replaceFirstChar { it.lowercaseChar() }}",
    firmware = FirmwareHistoryInfo(P8_MODEL, P8_UPGRADE, startedAt.takeIf { it > 0 }),
)
