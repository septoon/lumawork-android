package ru.lumastack.lumawork.ui.tools

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import ru.lumastack.lumawork.data.tools.*

private val V10Stage.instructions get() = when (this) {
    V10Stage.Boot -> "Проверьте маркировку UniTodi V10. Подключите пинпад через USB OTG. При включении часто нажимайте зелёную клавишу до появления системного меню."
    V10Stage.Vos -> "После записи загрузчика дважды нажмите зелёную клавишу. Отключите и снова подключите USB. При включении нажимайте зелёную клавишу. Дождитесь запроса загрузки VOS."
    V10Stage.App -> "Дождитесь автоматической перезагрузки после установки VOS. При включении часто нажимайте зелёную клавишу до появления системного меню. Кабель оставьте подключённым."
}

private val V10Stage.confirmation get() = when (this) {
    V10Stage.Boot -> "На корпусе указано UniTodi V10, открыто системное меню."
    V10Stage.Vos -> "Подключён тот же V10. После перезапуска он запрашивает VOS."
    V10Stage.App -> "На том же V10 после установки VOS открыто системное меню."
}

@Composable
internal fun V10Panel(model: ToolsViewModel, tools: ToolsUiState, usb: UsbToolsState, state: V10UiState) {
    val controller = model.v10
    val stage = state.stage
    val progress = state.progress
    val active = progress?.active == true
    val complete = progress?.written == true && progress.stage == V10Stage.App
    val editable = !tools.globalInstallBusy && !active && !state.loading
    val colors = ToolsColors.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(controller::importZip)
    }
    val saved = tools.files.firstOrNull {
        !it.downloading && it.name.equals(V10_ZIP, true) && it.remotePath == "$V10_FTP/${it.name}"
    }
    val candidates = usb.devices.filter { it.isV10Candidate() }
    val device = candidates.singleOrNull()
    var confirm by remember(stage, device?.key, state.ready) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ToolCard("UniTodi V10 · MoreFun") {
            if (state.ready) {
                Text("$V10_ZIP · все три файла проверены", color = colors.mint)
                if (editable && progress == null && stage == V10Stage.Boot) {
                    val last = tools.snapshot.history.firstOrNull {
                        it.firmware?.model == "UniTodi V10" && it.kind == ToolsEventKind.InstallationWritten
                    }
                    val previous = V10Stage.entries.find { it.title == last?.firmware?.mode }
                    if (last != null && previous != null && previous != V10Stage.App) {
                        Text("Последняя запись · ${previous.title} · ${toolDate(last.time)}")
                        TextButton(onClick = { controller.continueAfter(previous) }) { Text("Продолжить на том же пинпаде") }
                    }
                }
                if (editable) TextButton(onClick = controller::reset) { Text("Сбросить комплект и этапы") }
            } else if (state.loading) {
                val transfer = state.download
                Text(state.message.orEmpty())
                val fraction = transfer?.progress
                if (fraction == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                else LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                if (transfer?.canCancel == true) TextButton(onClick = controller::cancelDownload) { Text("Отменить загрузку") }
            } else {
                Text("$V10_ZIP · загрузчик, ОС и приложение")
                if (saved != null) ToolsActionButton("Использовать скачанный ZIP", { controller.saved(saved.id) },
                    Modifier.fillMaxWidth(), enabled = editable, primary = true)
                ToolsActionButton("Открыть FTP", model::openV10ArchivePicker, Modifier.fillMaxWidth(), enabled = editable, primary = saved == null)
                TextButton(onClick = { picker.launch(arrayOf("application/zip", "application/octet-stream")) }, enabled = editable) {
                    Text("Выбрать ZIP на телефоне")
                }
            }
            if (!state.loading) state.message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (progress?.historyError == true) Text("Не удалось обновить журнал в истории.", color = MaterialTheme.colorScheme.error)
        }
        if (complete) {
            ToolCard("Приложение 00.00.27 записано") {
                Text("Оставьте кабель подключённым до автоматической перезагрузки. Дождитесь запуска платёжного приложения и проверьте версию 00.00.27. Затем подключите пинпад к терминалу MoreFun.")
            }
        } else if (state.ready || active) {
            ToolsStepCard(stage.ordinal + 1, stage.title, colors.orange, decoration = ToolsIcons.terminal) {
                if (progress != null && progress.active) {
                    Text(progress.message)
                    LinearProgressIndicator(progress = { progress.percent / 100f }, modifier = Modifier.fillMaxWidth())
                    Text("Не отключайте USB. Дождитесь подтверждения записи.")
                    if (stage == V10Stage.Vos) Text("При автоматической перезагрузке сразу нажимайте зелёную клавишу для входа в системное меню.")
                } else {
                    if (progress?.written == true) Text("${progress.stage.title} · запись подтверждена", color = colors.mint)
                    if (progress != null && !progress.written) {
                        Text(progress.message, color = MaterialTheme.colorScheme.error)
                        Text("Запись не подтверждена. Проверьте экран V10 и журнал в «Истории» перед повтором.")
                    }
                    if (stage == V10Stage.Vos && device != null && device.key != state.previousKey) {
                        Text("Проверьте, что на экране V10 появился запрос загрузки VOS. Оставьте кабель подключённым.")
                    } else {
                        Text(stage.instructions)
                    }
                    when {
                        !usb.hostSupported -> Text("Телефон не поддерживает USB Host.")
                        candidates.size > 1 -> Text("Оставьте подключённым один пинпад V10.")
                        device == null -> Text("Ожидание V10 по USB…", color = colors.muted)
                        state.previousKey == device.key -> Text("Ожидание повторного подключения V10…")
                        !device.hasPermission -> {
                            usb.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                            ToolsActionButton("Разрешить USB-доступ", { controller.requestPermission(device.key) },
                                Modifier.fillMaxWidth(), enabled = editable && usb.permissionPending == null)
                        }
                        else -> ToolsActionButton("Записать · ${stage.title}", { confirm = true },
                            Modifier.fillMaxWidth(), enabled = editable, primary = true)
                    }
                }
            }
        }
    }
    if (confirm && device != null && device.hasPermission && editable) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("${stage.ordinal + 1} из 3 · ${stage.title}") },
        text = { Text("${stage.confirmation}\n\nВо время записи не отключайте кабель. Обрыв питания может повредить прошивку.") },
        confirmButton = { TextButton(onClick = { confirm = false; controller.start(stage, device.key) }) { Text("Начать запись") } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("Отмена") } },
    )
}
