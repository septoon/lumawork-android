package ru.lumastack.lumawork.ui.tools

import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ru.lumastack.lumawork.data.tools.FirmwareHistoryRecord
import ru.lumastack.lumawork.data.tools.historyResultDetail

private val historyDayFormat = DateTimeFormatter.ofPattern("dd.MM.yyyy")

@Composable
internal fun ToolsHistoryDayHeader(day: LocalDate?, today: LocalDate) {
    val label = when (day) {
        today -> "Сегодня"
        today.minusDays(1) -> "Вчера"
        null -> "Дата неизвестна"
        else -> historyDayFormat.format(day)
    }
    Text(label, Modifier.padding(start = 4.dp, top = 4.dp),
        style = MaterialTheme.typography.titleSmall, color = ToolsColors.current.ink)
}

internal val FirmwareHistoryRecord.displayDate: String get() = when {
    startedAt != null -> "Начало · ${toolDate(requireNotNull(startedAt))}"
    resultTime > 0 -> "Время результата · ${toolDate(resultTime)}"
    else -> "Время операции неизвестно"
}

@Composable
internal fun FirmwareHistoryCard(entry: FirmwareHistoryRecord, editing: Boolean, onDelete: () -> Unit,
    onShare: () -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp),
        color = ToolsColors.current.card, contentColor = ToolsColors.current.ink) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                HistoryHeader(entry.model, entry.displayDate, expanded, Modifier.weight(1f)) { expanded = !expanded }
                IconButton(onClick = onShare) { Icon(Icons.Outlined.Share, contentDescription = "Поделиться логом") }
                IconButton(onClick = onDelete, enabled = editing,
                    colors = IconButtonDefaults.iconButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                    Icon(Icons.Outlined.Delete, contentDescription = "Удалить запись о прошивке")
                }
            }
            if (expanded) {
                HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("${entry.info.mode} · ${entry.resultLabel}", style = MaterialTheme.typography.labelLarge)
                    entry.result?.let { event ->
                        SelectionContainer {
                            Text(event.detail.historyResultDetail(entry.info), style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    if (entry.info.log.isNotEmpty()) SelectionContainer {
                        Column(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            val formatter = remember { DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault()) }
                            entry.info.log.forEach { line ->
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(formatter.format(Instant.ofEpochMilli(line.time)), Modifier.width(64.dp), style = MaterialTheme.typography.labelSmall)
                                    Text(line.detail, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                    entry.bootConfirmation?.let { event ->
                        Text("Загрузка подтверждена инженером · ${toolDate(event.time)}", style = MaterialTheme.typography.bodySmall)
                    }
                    listOfNotNull(entry.result?.request?.number, entry.bootConfirmation?.request?.number).distinct().forEach { number ->
                        Text("Заявка: $number", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

@Composable
internal fun OtherToolsHistoryHeader(expanded: Boolean, onToggle: () -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp),
        color = ToolsColors.current.card, contentColor = ToolsColors.current.ink) {
        HistoryHeader("Другие события инструментов", subtitle = null, expanded, onToggle = onToggle)
    }
}

@Composable
private fun HistoryHeader(title: String, subtitle: String?, expanded: Boolean, modifier: Modifier = Modifier, onToggle: () -> Unit) {
    Row(modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onToggle)
        .semantics { stateDescription = if (expanded) "Развёрнуто" else "Свёрнуто" }
        .padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            subtitle?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
        Icon(if (expanded) Icons.Outlined.KeyboardArrowUp else Icons.Outlined.KeyboardArrowDown, contentDescription = null)
    }
}

internal suspend fun shareFirmwareHistory(context: Context, entry: FirmwareHistoryRecord) {
    val file = withContext(Dispatchers.IO) {
        val directory = File(context.cacheDir, "firmware-logs")
        check(directory.isDirectory || directory.mkdirs())
        val cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1)
        directory.listFiles()?.filter { it.lastModified() < cutoff }?.forEach { it.delete() }
        val formatter = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss XXX").withZone(ZoneId.systemDefault())
        val report = entry.shareText { formatter.format(Instant.ofEpochMilli(it)) }
        File.createTempFile("firmware-", ".txt", directory).also { it.writeText(report) }
    }
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file, "${entry.model} - журнал прошивки.txt")
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_STREAM, uri)
        clipData = ClipData.newRawUri("Журнал прошивки", uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(send, "Поделиться журналом прошивки"))
}
