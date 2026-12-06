package ru.lumastack.lumawork.ui.assistant

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import ru.lumastack.lumawork.data.assistant.AssistantState
import java.io.File

@Composable
internal fun AssistantComposer(
    model: AssistantViewModel,
    state: AssistantState,
    offline: Boolean,
    focus: FocusRequester,
    onSend: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val keyboard = LocalSoftwareKeyboardController.current
    var listening by remember { mutableStateOf(false) }
    val dictation = remember(model) {
        AssistantDictation(
            context,
            { text -> model.draft(listOf(model.state.value.saved.draft, text).filter(String::isNotBlank).joinToString(" ")) },
            { listening = it },
            model::notice,
        )
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(dictation, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) dictation.close()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            dictation.close()
        }
    }
    val audioPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) dictation.start() else model.notice("Для диктовки разрешите доступ к микрофону.")
    }
    var attachmentMenu by remember { mutableStateOf(false) }
    var cameraPath by rememberSaveable(model) { mutableStateOf<String?>(null) }
    val photo = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) model.attach(uri, image = true)
    }
    val file = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) model.attach(uri)
    }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { success ->
        val captured = cameraPath?.let(::File)
        cameraPath = null
        if (success && captured != null) {
            model.attach(Uri.fromFile(captured), image = true) { captured.delete() }
        } else {
            captured?.delete()
        }
    }
    fun takePicture() {
        try {
            val captured = File.createTempFile("assistant-photo-", ".jpg", context.cacheDir)
            cameraPath = captured.absolutePath
            camera.launch(FileProvider.getUriForFile(context, "${context.packageName}.files", captured))
        } catch (_: Exception) {
            cameraPath?.let(::File)?.delete()
            cameraPath = null
            model.notice("Не удалось открыть камеру.")
        }
    }
    val cameraPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) takePicture() else model.notice("Для съёмки фото разрешите доступ к камере.")
    }

    val deleting = state.saved.conversationId in state.deleting
    val canWrite = !state.initializing && !state.full && !deleting
    val canUseTools = canWrite && !state.sending && !state.preparingAttachment
    val canSend = canUseTools && !offline && !state.loadingMessages && !listening &&
        (state.saved.draft.isNotBlank() || state.attachment != null)
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val draft = state.saved.draft
    val buttonColors = IconButtonDefaults.iconButtonColors(contentColor = colors.onSurfaceVariant)

    Column(modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        if (state.canRetry) {
            TextButton(onClick = model::retry, enabled = !offline) {
                Icon(Icons.Outlined.Refresh, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Повторить последний запрос")
            }
        }
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(28.dp),
            color = colors.surface,
            shadowElevation = 2.dp,
            border = BorderStroke(1.dp, if (focused) colors.primary.copy(alpha = .7f) else colors.outlineVariant),
        ) {
            Column(Modifier.padding(4.dp)) {
                if (state.preparingAttachment) {
                    Column(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 4.dp)) {
                        Text("Подготовка вложения…", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                        LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 6.dp))
                    }
                }
                state.attachment?.let { attachment ->
                    Surface(
                        modifier = Modifier.fillMaxWidth().padding(start = 6.dp, end = 6.dp, top = 6.dp, bottom = 2.dp),
                        shape = RoundedCornerShape(18.dp),
                        color = colors.surfaceContainerHigh,
                    ) {
                        Row(
                            Modifier.padding(start = 12.dp, end = 2.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                if (attachment.image != null) AssistantIcons.Photo else AssistantIcons.Document,
                                null, Modifier.size(20.dp), tint = colors.onSurfaceVariant,
                            )
                            Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                                Text(attachment.title, style = MaterialTheme.typography.labelLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                attachment.note?.let { note ->
                                    Text(note, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                                }
                            }
                            IconButton(onClick = model::removeAttachment, colors = buttonColors) {
                                Icon(Icons.Outlined.Close, "Убрать вложение", Modifier.size(18.dp))
                            }
                        }
                    }
                }
                if (listening && draft.isNotEmpty()) {
                    Text(
                        "Слушаю…",
                        Modifier.padding(start = 14.dp, top = 8.dp),
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.primary,
                    )
                }
                BoxWithConstraints {
                    val minTextWidth = 150.dp * LocalDensity.current.fontScale
                    val stacked = maxWidth < 48.dp * 3 + minTextWidth
                    Column {
                        if (stacked) {
                            AssistantDraftField(
                                draft, canWrite, listening, focus, interaction, model::draft,
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                            )
                        }
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
                            Box {
                                IconButton(
                                    onClick = { attachmentMenu = true },
                                    enabled = !offline && canUseTools && !listening,
                                    colors = buttonColors,
                                ) {
                                    Icon(Icons.Outlined.Add, "Добавить вложение", Modifier.size(22.dp))
                                }
                                DropdownMenu(expanded = attachmentMenu, onDismissRequest = { attachmentMenu = false }) {
                                    DropdownMenuItem(
                                        text = { Text("Фото") },
                                        leadingIcon = { Icon(AssistantIcons.Photo, null) },
                                        onClick = {
                                            attachmentMenu = false
                                            runCatching { photo.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
                                                .onFailure { model.notice("Фотогалерея недоступна.") }
                                        },
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Камера") },
                                        leadingIcon = { Icon(AssistantIcons.Camera, null) },
                                        enabled = context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY),
                                        onClick = {
                                            attachmentMenu = false
                                            if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                                                takePicture()
                                            } else {
                                                cameraPermission.launch(Manifest.permission.CAMERA)
                                            }
                                        },
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Файл") },
                                        leadingIcon = { Icon(AssistantIcons.Document, null) },
                                        onClick = {
                                            attachmentMenu = false
                                            runCatching { file.launch(AssistantDocumentTypes) }
                                                .onFailure { model.notice("Выбор файлов недоступен.") }
                                        },
                                    )
                                }
                            }
                            if (stacked) {
                                Spacer(Modifier.weight(1f))
                            } else {
                                AssistantDraftField(
                                    draft, canWrite, listening, focus, interaction, model::draft,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            IconButton(
                                onClick = {
                                    if (listening) dictation.finish()
                                    else if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) dictation.start()
                                    else audioPermission.launch(Manifest.permission.RECORD_AUDIO)
                                },
                                enabled = listening || canUseTools,
                                colors = if (listening) IconButtonDefaults.iconButtonColors(contentColor = colors.primary) else buttonColors,
                            ) {
                                Icon(
                                    if (listening) Icons.Outlined.Check else AssistantIcons.Mic,
                                    if (listening) "Завершить диктовку" else "Диктовать сообщение",
                                    Modifier.size(21.dp),
                                )
                            }
                            IconButton(
                                onClick = {
                                    if (state.sending) model.stop()
                                    else {
                                        dictation.close()
                                        keyboard?.hide()
                                        onSend()
                                    }
                                },
                                enabled = state.sending || canSend,
                            ) {
                                val active = state.sending || canSend
                                Surface(
                                    modifier = Modifier.size(36.dp),
                                    shape = CircleShape,
                                    color = if (active) colors.primary else colors.surfaceContainerHigh,
                                    contentColor = if (active) colors.onPrimary else colors.onSurfaceVariant.copy(alpha = .55f),
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        if (state.sending) {
                                            Surface(
                                                Modifier.size(11.dp).semantics { contentDescription = "Остановить ответ" },
                                                shape = RoundedCornerShape(2.dp),
                                                color = LocalContentColor.current,
                                            ) {}
                                        } else {
                                            Icon(AssistantIcons.ArrowUp, "Отправить сообщение", Modifier.size(21.dp))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AssistantDraftField(
    draft: String,
    canWrite: Boolean,
    listening: Boolean,
    inputFocus: FocusRequester,
    interaction: MutableInteractionSource,
    onDraftChange: (String) -> Unit,
    modifier: Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val textStyle = MaterialTheme.typography.bodyLarge
    var input by remember { mutableStateOf(TextFieldValue(draft, TextRange(draft.length))) }
    val fieldValue = if (input.text == draft) input else TextFieldValue(draft, TextRange(draft.length))
    SideEffect { input = fieldValue }
    BasicTextField(
        value = fieldValue,
        onValueChange = { edited ->
            input = edited
            if (edited.text != draft) onDraftChange(edited.text)
        },
        enabled = canWrite && !listening,
        modifier = modifier.focusRequester(inputFocus).semantics { contentDescription = "Сообщение помощнику" },
        interactionSource = interaction,
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        textStyle = textStyle.copy(color = if (canWrite) colors.onSurface else colors.onSurfaceVariant),
        cursorBrush = SolidColor(colors.primary),
        maxLines = 5,
        decorationBox = { innerTextField ->
            Box(
                Modifier.heightIn(min = 48.dp).padding(vertical = 10.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (draft.isEmpty()) {
                    Text(
                        if (listening) "Слушаю…" else "Спросите помощника",
                        color = colors.onSurfaceVariant,
                        style = textStyle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                innerTextField()
            }
        },
    )
}

private val AssistantDocumentTypes = arrayOf(
    "image/*", "application/pdf", "text/*", "application/json", "application/xml", "application/rtf",
    "application/msword", "application/vnd.ms-excel",
    "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
)
