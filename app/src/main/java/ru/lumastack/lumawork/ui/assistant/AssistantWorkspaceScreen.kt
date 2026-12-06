package ru.lumastack.lumawork.ui.assistant

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.ThumbUp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import ru.lumastack.lumawork.data.assistant.AssistantMessage
import ru.lumastack.lumawork.data.assistant.AssistantState
import ru.lumastack.lumawork.data.backpack.BackpackRepository
import ru.lumastack.lumawork.data.simpleone.SimpleOneRepository
import ru.lumastack.lumawork.data.wiki.WikiRepository
import ru.lumastack.lumawork.domain.model.AppSession
import ru.lumastack.lumawork.ui.adaptive.AppWidthClass
import ru.lumastack.lumawork.ui.shell.AppHeaderSegments
import ru.lumastack.lumawork.ui.theme.appScreenBackground
import ru.lumastack.lumawork.ui.wiki.WikiCatalogInfoAction
import ru.lumastack.lumawork.ui.wiki.WikiRoute
import ru.lumastack.lumawork.ui.wiki.WikiViewModel

private val AssistantChatWidth = 720.dp
private val AssistantChatGutter = 16.dp

@Composable
fun AssistantWorkspaceRoute(
    session: AppSession,
    offline: Boolean,
    wiki: WikiRepository,
    simpleOne: SimpleOneRepository,
    backpack: BackpackRepository,
    widthClass: AppWidthClass,
    models: ViewModelStoreOwner,
    section: String,
    onSection: (String) -> Unit,
) {
    val context = LocalContext.current
    val model: AssistantViewModel = viewModel(
        viewModelStoreOwner = models,
        key = "assistant",
        factory = AssistantViewModel.factory(context, session, offline, simpleOne, backpack),
    )
    val state by model.state.collectAsStateWithLifecycle()
    val wikiModel: WikiViewModel? = if (section == "wiki") {
        viewModel(
            viewModelStoreOwner = models,
            key = "wiki-${session.user.id}-$offline",
            factory = WikiViewModel.factory(wiki, session.user.id, offline),
        )
    } else null
    val sectionState = rememberSaveableStateHolder()
    val snackbar = remember { SnackbarHostState() }
    var history by rememberSaveable { mutableStateOf(false) }
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(state.notice) {
        val message = state.notice ?: return@LaunchedEffect
        val result = snackbar.showSnackbar(message, actionLabel = if (state.canRetry) "Повторить" else null)
        model.notice(null)
        if (result == SnackbarResult.ActionPerformed) model.retry()
    }
    AppHeaderSegments(
        titles = listOf("Чат", "Вики"),
        selectedIndex = if (section == "wiki") 1 else 0,
        onSelect = {
            keyboard?.hide()
            onSection(if (it == 0) "chat" else "wiki")
        },
        actions = {
            if (wikiModel != null) {
                WikiCatalogInfoAction(wikiModel)
            } else {
                if (state.messages.isNotEmpty() || state.conversation != null) {
                    IconButton(
                        onClick = {
                            keyboard?.hide()
                            model.newChat()
                        },
                        enabled = !state.initializing,
                    ) {
                        Icon(AssistantIcons.NewChat, "Новый чат", Modifier.size(22.dp))
                    }
                }
                IconButton(
                    onClick = {
                        keyboard?.hide()
                        history = true
                        model.history()
                    },
                    enabled = !state.initializing,
                ) {
                    Icon(AssistantIcons.History, "История чатов", Modifier.size(22.dp))
                }
            }
        },
    )
    Scaffold(
        modifier = Modifier.background(appScreenBackground()),
        containerColor = Color.Transparent,
        snackbarHost = { if (wikiModel != null) SnackbarHost(snackbar) },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            sectionState.SaveableStateProvider(if (section == "wiki") "wiki" else "chat") {
                if (wikiModel != null) {
                    WikiRoute(wikiModel, widthClass, Modifier.weight(1f))
                } else {
                    AssistantChat(
                        model, state, offline, snackbar,
                        Modifier.weight(1f).align(Alignment.CenterHorizontally).consumeWindowInsets(padding),
                    )
                }
            }
        }
    }
    if (history) AssistantHistory(model, state, offline, onClose = { history = false })
}

@Composable
private fun AssistantChat(
    model: AssistantViewModel,
    state: AssistantState,
    offline: Boolean,
    snackbar: SnackbarHostState,
    modifier: Modifier,
) {
    val list = key(state.saved.conversationId) { rememberLazyListState() }
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    val inputFocus = remember { FocusRequester() }
    val followDistance = with(LocalDensity.current) { 96.dp.roundToPx() }
    val nearBottom by remember(list, followDistance) {
        derivedStateOf { list.firstVisibleItemIndex <= 1 && list.firstVisibleItemScrollOffset <= followDistance }
    }
    val messages = state.messages
    val isEmpty = messages.isEmpty() && !state.initializing && !state.loadingMessages &&
        state.activity == null && !state.full && state.messageCursor == null

    LaunchedEffect(list, messages.lastOrNull()?.id, state.activity, state.full) {
        if (nearBottom && !list.isScrollInProgress) list.requestScrollToItem(0)
    }

    fun editDraft(text: String) {
        model.draft(text)
        if (!state.initializing && !state.full && state.saved.conversationId !in state.deleting && inputFocus.requestFocus()) {
            keyboard?.show()
        }
    }

    Column(
        modifier.imePadding().widthIn(max = AssistantChatWidth).fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        state.conversation?.title?.takeIf(String::isNotBlank)?.let { title ->
            Text(
                title,
                Modifier.fillMaxWidth().padding(horizontal = AssistantChatGutter, vertical = 6.dp),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (offline) {
            Text(
                "Без сети · сохранённые чаты доступны для чтения",
                Modifier.padding(horizontal = AssistantChatGutter, vertical = 8.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (isEmpty) {
                AssistantEmptyChat(onPrompt = ::editDraft)
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    state = list,
                    // Anchor the newest answer as it grows during streaming.
                    reverseLayout = true,
                    contentPadding = PaddingValues(horizontal = AssistantChatGutter, vertical = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(20.dp, Alignment.Top),
                ) {
                    if (state.full) item(key = "limit") {
                        Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                            Column(Modifier.fillMaxWidth().padding(14.dp)) {
                                Text("Лимит этого чата исчерпан. Создайте новый чат.")
                                TextButton(onClick = model::newChat) { Text("Новый чат") }
                            }
                        }
                    }
                    state.activity?.let { activity ->
                        item(key = "activity") {
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                                Text(activity, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                    items(messages.asReversed(), key = { "message:${it.id}" }, contentType = { it.role }) { message ->
                        AssistantBubble(message, model, offline, onEdit = { editDraft(message.content) })
                    }
                    if (state.messageCursor != null) item(key = "older") {
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            TextButton(onClick = model::moreMessages, enabled = !state.loadingMessages && !state.sending) {
                                Text("Предыдущие сообщения")
                            }
                        }
                    }
                    if (state.initializing || state.loadingMessages) item(key = "loading") {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                }
                if (!nearBottom && messages.isNotEmpty()) {
                    OutlinedIconButton(
                        onClick = { scope.launch { list.animateScrollToItem(0) } },
                        modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 6.dp),
                        shape = CircleShape,
                        colors = IconButtonDefaults.outlinedIconButtonColors(
                            containerColor = MaterialTheme.colorScheme.surface,
                            contentColor = MaterialTheme.colorScheme.onSurface,
                        ),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    ) {
                        Icon(AssistantIcons.ArrowUp, "К последнему сообщению", Modifier.size(19.dp).rotate(180f))
                    }
                }
            }
            SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
        }
        AssistantComposer(
            model, state, offline, inputFocus,
            onSend = {
                list.requestScrollToItem(0)
                model.send()
            },
            modifier = Modifier.padding(horizontal = AssistantChatGutter, vertical = 8.dp),
        )
    }
}

@Composable
private fun AssistantEmptyChat(onPrompt: (String) -> Unit) {
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = AssistantChatGutter, vertical = 20.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        item {
            Text(
                "Чем помочь?",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(16.dp))
        }
        item {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(2.dp),
                maxItemsInEachRow = 2,
            ) {
                listOf("Найти инструкцию", "Проверить пробег", "Расходы на топливо").forEach { prompt ->
                    AssistChip(
                        onClick = { onPrompt(prompt) },
                        label = { Text(prompt) },
                        shape = CircleShape,
                        colors = AssistChipDefaults.assistChipColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                    )
                }
            }
        }
    }
}

@Composable
private fun AssistantBubble(
    message: AssistantMessage,
    model: AssistantViewModel,
    offline: Boolean,
    onEdit: () -> Unit,
) {
    val user = message.role == "user"
    val colors = MaterialTheme.colorScheme
    val fileName = message.attachmentMeta?.get("fileName")?.jsonPrimitive?.contentOrNull
    val image = message.attachmentMeta?.get("kind")?.jsonPrimitive?.contentOrNull == "image"
    val attachmentTitle = fileName ?: "Изображение".takeIf { image }
    val claim = message.primaryClaim
    val sources = message.sources

    Column(Modifier.fillMaxWidth(), horizontalAlignment = if (user) Alignment.End else Alignment.Start) {
        if (user) {
            Box(Modifier.fillMaxWidth(.87f), contentAlignment = Alignment.CenterEnd) {
                Surface(
                    shape = RoundedCornerShape(22.dp),
                    color = colors.surfaceContainerHighest,
                    contentColor = colors.onSurface,
                ) {
                    Column(
                        Modifier.padding(horizontal = 15.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (attachmentTitle != null) {
                            AssistantMessageAttachment(attachmentTitle, image)
                        }
                        if (message.content != attachmentTitle) SelectionContainer { AssistantRichText(message.content) }
                    }
                }
            }
        } else {
            if (attachmentTitle != null) {
                AssistantMessageAttachment(attachmentTitle, image)
                Spacer(Modifier.height(4.dp))
            }
            if (message.content != attachmentTitle) SelectionContainer { AssistantRichText(message.content) }
            if (sources.isNotEmpty()) {
                Text(
                    "Источники: ${sources.joinToString(", ") { sourceName(it) }}",
                    Modifier.padding(top = 8.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
            if (claim?.get("state")?.jsonPrimitive?.contentOrNull?.lowercase() in listOf("candidate", "disputed")) {
                Text(
                    "Сведения требуют проверки",
                    Modifier.padding(top = 4.dp),
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.onSurfaceVariant,
                )
            }
        }
        AssistantMessageActions(message, model, offline, user, claim != null, onEdit)
    }
}

@Composable
private fun AssistantMessageAttachment(title: String, image: Boolean) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(if (image) AssistantIcons.Photo else AssistantIcons.Document, null, Modifier.size(18.dp))
        SelectionContainer { Text(title, style = MaterialTheme.typography.labelLarge) }
    }
}

@Composable
private fun AssistantMessageActions(
    message: AssistantMessage,
    model: AssistantViewModel,
    offline: Boolean,
    user: Boolean,
    hasClaim: Boolean,
    onEdit: () -> Unit,
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val buttonColors = IconButtonDefaults.iconButtonColors(contentColor = colors.onSurfaceVariant)
    Row(Modifier.horizontalScroll(rememberScrollState())) {
        if (user) {
            IconButton(onClick = onEdit, colors = buttonColors) {
                Icon(Icons.Outlined.Edit, "Изменить сообщение", Modifier.size(18.dp))
            }
        }
        IconButton(onClick = {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Сообщение", message.content))
        }, colors = buttonColors) {
            Icon(AssistantIcons.Copy, "Копировать сообщение", Modifier.size(18.dp))
        }
        IconButton(onClick = {
            val intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, message.content)
            runCatching { context.startActivity(Intent.createChooser(intent, "Поделиться сообщением")) }
                .onFailure { model.notice("Не удалось открыть экспорт сообщения.") }
        }, colors = buttonColors) {
            Icon(Icons.Outlined.Share, "Поделиться сообщением", Modifier.size(18.dp))
        }
        if (!user && hasClaim) {
            val feedback = message.attachmentMeta?.get("knowledgeFeedback")?.jsonPrimitive?.contentOrNull
            val feedbackColors = IconButtonDefaults.iconButtonColors(
                contentColor = colors.onSurfaceVariant,
                disabledContentColor = colors.onSurfaceVariant.copy(alpha = .45f),
            )
            IconButton(onClick = { model.feedback(message, "support") }, enabled = feedback == null && !offline, colors = feedbackColors) {
                Icon(
                    Icons.Outlined.ThumbUp,
                    if (feedback == "support") "Отмечено: полезно" else "Полезно",
                    Modifier.size(18.dp),
                    tint = if (feedback == "support") colors.primary else LocalContentColor.current,
                )
            }
            IconButton(onClick = { model.feedback(message, "contradict") }, enabled = feedback == null && !offline, colors = feedbackColors) {
                Icon(
                    Icons.Outlined.ThumbUp,
                    if (feedback == "contradict") "Отмечено: есть ошибка" else "Есть ошибка",
                    Modifier.size(18.dp).rotate(180f),
                    tint = if (feedback == "contradict") colors.primary else LocalContentColor.current,
                )
            }
        }
    }
}

private fun sourceName(value: String) = when (value.lowercase()) {
    "wiki" -> "Вики"
    "routes" -> "Маршруты"
    "fuel" -> "Топливо"
    "vehicles" -> "Авто"
    "maintenance" -> "Обслуживание"
    "active_requests" -> "Активные заявки"
    "closed_requests" -> "Закрытые заявки"
    "request_details" -> "Заявка"
    "backpack" -> "Рюкзак"
    "ftp" -> "FTP"
    "document" -> "Документ"
    "vision" -> "Изображение"
    else -> value
}
