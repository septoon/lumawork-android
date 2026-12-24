package ru.lumastack.lumawork.ui.tools

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import ru.lumastack.lumawork.R
import androidx.compose.ui.unit.dp
import ru.lumastack.lumawork.data.tools.*

private val V10Stage.instructions get() = when (this) {
    V10Stage.Boot -> "Проверьте маркировку UniTodi V10. Подключите пинпад через USB OTG. При включении часто нажимайте зелёную клавишу до появления системного меню."
    V10Stage.Vos -> "«UPDATE BOOT SUCC! PLS UPDATE NEW VOS!» — загрузчик записан. Дважды нажмите зелёную клавишу, отключите и снова подключите USB.\n\n«SELF TEST ERROR! PLEASE DOWNLOAD VOS!!» — V10 готов к загрузке ОС. Оставьте кабель подключённым и начните запись VOS."
    V10Stage.App -> "Оставьте USB подключённым. Если системное меню уже открыто, переходите к записи приложения. Если V10 перезагружается, часто нажимайте зелёную клавишу до появления меню."
}

private val V10Stage.confirmation get() = when (this) {
    V10Stage.Boot -> "На корпусе указано UniTodi V10, открыто системное меню."
    V10Stage.Vos -> "После ручного переподключения того же V10 на экране появилось «PLEASE DOWNLOAD VOS!!»."
    V10Stage.App -> "На том же V10 после установки VOS открыто системное меню."
}

@Composable
internal fun V10Panel(model: ToolsViewModel, tools: ToolsUiState, usb: UsbToolsState, state: V10UiState) {
    val controller = model.v10
    LaunchedEffect(controller) { controller.restore() }
    val stage = state.stage
    val progress = state.progress
    val active = progress?.active == true
    val complete = progress?.complete == true
    val editable = !tools.globalInstallBusy && !active && !state.loading
    val colors = ToolsColors.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(controller::importZip)
    }
    val choices = remember(tools.files, state.library) {
        val versions = state.library.archives.map { FirmwareChoice(it.id, it.name, it.version) }
        val imported = state.library.archives.mapNotNull { it.sourcePath }.toSet()
        val downloads = tools.files.filter {
            !it.downloading && it.name.endsWith(".zip", true) && it.remotePath?.startsWith("$V10_FTP/") == true &&
                it.remotePath !in imported
        }.distinctBy { it.remotePath }.map { FirmwareChoice("ftp:${it.id}", it.name, null) }
        versions + downloads
    }
    val candidates = usb.devices.filter { it.isV10Candidate() }
    val device = candidates.singleOrNull()
    var confirm by remember(stage, device?.key, state.library.selected) { mutableStateOf(false) }
    val connected = device != null && device.key != state.previousKey
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        ToolsStepCard(1, "Пинпад", colors.orange, artwork = R.drawable.tools_unitodi_v10) {
            Text("UniTodi V10 · MoreFun 960 Android", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        }
        ToolsStepCard(2, "Комплект прошивки", colors.mint) {
            FirmwareVersionSelector(
                "Комплект V10 · ZIP", choices, state.library.selected, editable && state.canChange,
                onImport = { picker.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream")) },
                onFtp = model::openV10ArchivePicker,
                onArchive = { id ->
                    if (id.startsWith("ftp:")) controller.saved(id.removePrefix("ftp:")) else controller.select(id)
                },
            )
            if (state.loading) {
                val transfer = state.download
                Text(state.message.orEmpty(), style = MaterialTheme.typography.bodyMedium)
                val fraction = transfer?.progress
                if (fraction == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                else LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                if (transfer?.canCancel == true) TextButton(onClick = controller::cancelDownload) { Text("Отменить загрузку") }
            } else if (state.app != null && !state.ready) {
                Text("Для записи этой версии загрузите комплект из папки «ПО для V10» на FTP.",
                    color = MaterialTheme.colorScheme.error)
            } else if (!active && !state.canChange) {
                Text("Для смены комплекта сначала сбросьте этапы записи.", style = MaterialTheme.typography.bodySmall)
            }
            if (state.image != null) V10FileList(state)
            else if (!state.loading) Text("В ZIP должны быть загрузчик, ОС VOS и приложение APP. После импорта комплект останется в списке версий.",
                style = MaterialTheme.typography.bodyMedium)
            if (!state.loading) state.message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (progress?.historyError == true) Text("Не удалось обновить журнал в истории.", color = MaterialTheme.colorScheme.error)
            if (editable && state.ready && progress == null && stage == V10Stage.Boot) {
                val last = tools.snapshot.history.firstOrNull {
                    it.firmware?.model == "UniTodi V10" && it.kind == ToolsEventKind.InstallationWritten
                }
                val previous = V10Stage.entries.find { it.title == last?.firmware?.mode }
                if (last != null && previous != null && previous != V10Stage.App) {
                    Text("Последняя запись · ${previous.title} · ${toolDate(last.time)}")
                    TextButton(onClick = { controller.continueAfter(previous) }) { Text("Продолжить на том же пинпаде") }
                }
            }
        }
        if (complete) {
            ToolCard("Прошивка завершена") {
                FirmwareSummaryRow(Icons.Outlined.CheckCircle, "Записаны все 3 файла", colors.mint, emphasized = true)
                Text("«Переподключение 1/5» может появиться, пока V10 ищет терминал. Повторная запись не требуется.")
                Text("Подключите V10 к выключенному MoreFun. Включите терминал и разрешите доступ к PinPad.")
                state.image?.let { app ->
                    val note = if (app.version == "00.00.27") " После загрузки конфигурации возможна 00.00.28." else ""
                    Text("После инициализации проверьте версию на V10. Установлена ${app.version}.$note")
                }
                ToolsActionButton("Подготовить другой пинпад", controller::reset, Modifier.fillMaxWidth(), enabled = editable)
            }
        } else {
            ToolsStepCard(3, "Подключение", colors.blue, decoration = ToolsIcons.usb) {
                val status = when {
                    !usb.hostSupported -> "Устройство не поддерживает USB Host"
                    candidates.size > 1 -> "Оставьте подключённым один V10"
                    device == null -> "V10 не подключён"
                    !connected -> "Ожидание повторного подключения V10"
                    usb.permissionPending == device.key -> "Подтвердите разрешение USB на экране Android"
                    !device.hasPermission -> "V10 подключён · нужен доступ к USB"
                    else -> "V10 подключён · доступ к USB разрешён"
                }
                FirmwareSummaryRow(if (connected && device.hasPermission) Icons.Outlined.CheckCircle else ToolsIcons.usb,
                    status, colors.blue)
                if (!active) {
                    Text(stage.instructions, style = MaterialTheme.typography.bodyMedium)
                    if (connected && !device.hasPermission) {
                        usb.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                        ToolsActionButton("Разрешить USB-доступ", { controller.requestPermission(device.key) },
                            Modifier.fillMaxWidth(), enabled = editable && usb.permissionPending == null, icon = ToolsIcons.usb)
                    }
                }
            }
            ToolsStepCard(4, "Запись прошивки", colors.violet) {
                if (state.ready || active || stage != V10Stage.Boot) {
                    Text("Файл ${stage.ordinal + 1} из 3 · ${state.title(stage)}", style = MaterialTheme.typography.titleSmall)
                    Text(state.file(stage), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
                    if (progress != null && active) {
                        Text(progress.status, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        val percent = progress.percent
                        if (percent == null) LinearProgressIndicator(Modifier.fillMaxWidth(), color = colors.violet)
                        else LinearProgressIndicator(progress = { percent / 100f }, modifier = Modifier.fillMaxWidth(), color = colors.violet)
                        Text("Не отключайте USB до подтверждения записи.")
                        if (stage == V10Stage.Vos) Text("«SELF TEST ERROR! PLEASE DOWNLOAD VOS!!» может оставаться до конца записи. После неё V10 может сам открыть системное меню.")
                    } else {
                        if (progress != null && !progress.written) {
                            Text(progress.message, color = MaterialTheme.colorScheme.error)
                            Text(when {
                                !progress.failedBeforeWrite -> "Запись не подтверждена. Проверьте экран V10 и журнал в «Истории» перед повтором."
                                stage == V10Stage.Vos -> "Запись ОС не начиналась. Если на экране «UPDATE BOOT SUCC!», переподключите USB по инструкции выше. Повторите только этап 2 после появления «PLEASE DOWNLOAD VOS!!»."
                                else -> "Запись файла не начиналась. Проверьте подключение и режим пинпада."
                            })
                        }
                        ToolsActionButton("Записать файл ${stage.ordinal + 1} из 3", { confirm = true }, Modifier.fillMaxWidth(),
                            enabled = editable && state.ready && connected && device.hasPermission, primary = true)
                        if (editable && (stage != V10Stage.Boot || progress != null)) TextButton(onClick = controller::reset) { Text("Сбросить этапы записи") }
                    }
                } else {
                    Text(when {
                        state.loading -> "Идёт подготовка файлов…"
                        state.app != null -> "Для записи требуется проверенный комплект с FTP."
                        else -> "Выберите ZIP с прошивкой. После проверки файлов начните с загрузчика."
                    },
                        style = MaterialTheme.typography.bodyMedium, color = colors.muted)
                }
            }
        }
    }
    if (confirm && connected && device.hasPermission && editable) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("Файл ${stage.ordinal + 1} из 3 · ${state.title(stage)}") },
        text = { Text("${state.file(stage)}\n\n${stage.confirmation}\n\nВо время записи не отключайте кабель.") },
        confirmButton = { TextButton(onClick = { confirm = false; controller.start(stage, device.key) }) { Text("Начать запись") } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("Отмена") } },
    )
}

@Composable
private fun V10FileList(state: V10UiState) {
    val colors = ToolsColors.current
    val progress = state.progress
    ToolsSubpanel(colors.mint) {
        V10Stage.entries.forEachIndexed { index, file ->
            val written = index < state.stage.ordinal || progress?.complete == true
            val current = file == state.stage && (state.ready || progress?.active == true) && !written
            val failed = current && progress != null && !progress.active && !progress.written
            val status = when {
                written -> state.durations[file]?.let { "Записан за ${it / 1000} с" } ?: "Записан"
                failed -> "Ошибка"
                current && progress?.active == true -> progress.status
                current -> "Следующий файл"
                else -> null
            }
            val accent = when {
                written -> colors.mint
                failed -> MaterialTheme.colorScheme.error
                current -> colors.blue
                else -> colors.muted
            }
            if (index > 0) HorizontalDivider(color = colors.border)
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                if (written) Icon(Icons.Outlined.CheckCircle, "Записан", tint = colors.mint, modifier = Modifier.size(24.dp))
                else Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                    Text("${index + 1}", color = accent, fontWeight = FontWeight.Bold)
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(state.file(file), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium,
                        color = if (current) colors.blue else colors.ink, fontWeight = if (current) FontWeight.Bold else FontWeight.Normal)
                    Text(listOfNotNull(state.title(file), "${(state.size(file) + 512) / 1024} КиБ", status).joinToString(" · "),
                        color = accent, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}
