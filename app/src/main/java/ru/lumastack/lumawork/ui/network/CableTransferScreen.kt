package ru.lumastack.lumawork.ui.network

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import ru.lumastack.lumawork.data.network.CableMode
import ru.lumastack.lumawork.data.network.CablePeerInternet
import ru.lumastack.lumawork.data.network.NetworkSnapshot
import ru.lumastack.lumawork.data.network.cableEndpoint
import ru.lumastack.lumawork.data.network.canUseCable
import ru.lumastack.lumawork.ui.theme.AppCard

@Composable
internal fun CableTransferControls(
    snapshot: NetworkSnapshot,
    model: CableTransferModel,
    mode: CableMode,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val ui by model.state.collectAsStateWithLifecycle()
    val endpoint = snapshot.cableEndpoint()
    val permission = context.canUseCable()
    var trusted by remember { mutableStateOf(false) }
    var qr by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(remember {
        object : ActivityResultContracts.OpenMultipleDocuments() {
            override fun createIntent(context: Context, input: Array<String>): Intent =
                super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
        }
    }, model::prepare)
    val save = rememberLauncherForActivityResult(remember {
        object : ActivityResultContracts.CreateDocument("application/octet-stream") {
            override fun createIntent(context: Context, input: String): Intent =
                super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
        }
    }, model::save)
    DisposableEffect(lifecycle, model) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) model.stop("Сеанс остановлен при выходе с экрана.")
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            model.leave()
        }
    }
    LaunchedEffect(endpoint, permission) {
        if (endpoint == null || !permission) model.stop("Соединение по кабелю прервалось.")
    }
    LaunchedEffect(ui.address) { qr = false }

    CableCard {
        Text(if (mode == CableMode.Files) "Обмен напрямую" else "Проверка с другого конца кабеля",
            style = MaterialTheme.typography.titleMedium)
        Text(if (mode == CableMode.Files)
            "Выберите файлы для скачивания или примите один файл с ноутбука."
        else "Откройте страницу на ноутбуке. Телефон подтвердит связь по кабелю, а ноутбук отдельно проверит доступ к интернету.",
            style = MaterialTheme.typography.bodyMedium)
        if (mode == CableMode.Files && !ui.running) {
            OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) }, enabled = !ui.preparing) {
                Text(if (ui.preparing) "Подготавливаем файлы" else "Выбрать файлы")
            }
            ui.files.forEach { Text(it.name, style = MaterialTheme.typography.bodySmall) }
        }
        if (!ui.running) {
            when {
                !permission -> Text("Локальный доступ недоступен. Android требует разрешение для приёма соединений.")
                endpoint == null -> Text("Недоступно. Нужны подтверждённый Ethernet-линк и один локальный IPv4-адрес.")
                else -> {
                    androidx.compose.foundation.layout.Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(trusted, { trusted = it })
                        Text("Ноутбук подключён напрямую, и я ему доверяю.", style = MaterialTheme.typography.bodyMedium)
                    }
                    Text("Обычный HTTP по кабелю, без шифрования.", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Button(onClick = { model.start(mode, endpoint) },
                        enabled = trusted && !ui.preparing && ui.incoming == null) { Text("Открыть сеанс") }
                }
            }
        } else {
            val address = ui.address
            if (address == null) Text("Проверяем привязку к Ethernet…")
            if (address != null) {
                Text("Откройте на ноутбуке", style = MaterialTheme.typography.labelMedium)
                Text(address, style = MaterialTheme.typography.bodyLarge)
                androidx.compose.foundation.layout.Row {
                    TextButton(onClick = {
                        context.getSystemService(ClipboardManager::class.java)
                            ?.setPrimaryClip(ClipData.newPlainText("Адрес по кабелю", address))
                    }) { Text("Скопировать адрес") }
                    TextButton(onClick = { qr = !qr }) { Text(if (qr) "Скрыть QR" else "Показать QR") }
                }
                if (qr) remember(address) { cableQr(address) }?.let {
                    Image(it, "QR-код адреса", modifier = Modifier.size(176.dp))
                }
                ui.code?.let {
                    Text("Одноразовый код", style = MaterialTheme.typography.labelMedium)
                    Text(it, style = MaterialTheme.typography.headlineMedium)
                }
                if (ui.session.paired) Text("Связь браузера с телефоном по Ethernet подтверждена.")
                if (mode == CableMode.Diagnostics) Text(when (ui.session.peerInternet) {
                    CablePeerInternet.Untested -> "Интернет на ноутбуке ещё не проверен."
                    CablePeerInternet.Reached -> "Контрольный адрес ответил браузеру ноутбука. Маршрут ноутбука неизвестен."
                    CablePeerInternet.Unreachable -> "Ноутбук не получил ответ от контрольного адреса."
                })
                if (ui.seconds > 0) Text("До остановки сеанса — ${ui.seconds} с",
                    style = MaterialTheme.typography.bodySmall)
            }
            OutlinedButton(onClick = { model.stop() }) { Text("Остановить сеанс") }
        }
        ui.session.offer?.let { offer ->
            Text("Ноутбук предлагает файл", style = MaterialTheme.typography.titleSmall)
            Text(offer.name)
            if (offer.approved) Text("Подтверждено. Теперь отправьте файл в браузере.")
            else androidx.compose.foundation.layout.Row {
                Button(onClick = { model.decide(offer.id, true) }) { Text("Принять") }
                TextButton(onClick = { model.decide(offer.id, false) }) { Text("Отклонить") }
            }
        }
        ui.incoming?.let { file ->
            Text("Получен файл ${file.name}", style = MaterialTheme.typography.titleSmall)
            androidx.compose.foundation.layout.Row {
                Button(onClick = { save.launch(file.name) }) { Text("Сохранить файл") }
                TextButton(onClick = model::discard) { Text("Удалить") }
            }
        }
        ui.notice?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

@Composable
internal fun CableCard(content: @Composable ColumnScope.() -> Unit) {
    AppCard(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}

private fun cableQr(address: String) = runCatching {
    val size = 384
    val matrix = QRCodeWriter().encode(address, BarcodeFormat.QR_CODE, size, size)
    val pixels = IntArray(size * size) { point ->
        if (matrix[point % size, point / size]) android.graphics.Color.BLACK else android.graphics.Color.WHITE
    }
    Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888).asImageBitmap()
}.getOrNull()
