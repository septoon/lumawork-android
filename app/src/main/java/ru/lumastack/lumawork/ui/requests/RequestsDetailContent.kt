package ru.lumastack.lumawork.ui.requests

import ru.lumastack.lumawork.ui.theme.AppContentHorizontalPadding
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import androidx.core.content.edit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import ru.lumastack.lumawork.domain.requests.normalizedClosedAddress
import ru.lumastack.lumawork.BuildConfig
import ru.lumastack.lumawork.data.requests.RequestReferenceApi
import ru.lumastack.lumawork.data.simpleone.SimpleOneRepository
import ru.lumastack.lumawork.domain.model.AppSession
import ru.lumastack.lumawork.domain.requests.*
import ru.lumastack.lumawork.domain.simpleone.SimpleOneRequest
import ru.lumastack.lumawork.domain.simpleone.SimpleOneRequestSource
import ru.lumastack.lumawork.ui.home.HomeRouteBrowser
import ru.lumastack.lumawork.ui.simpleone.SimpleOneUiState
import ru.lumastack.lumawork.ui.theme.AppButton
import ru.lumastack.lumawork.ui.theme.AppFormDialog
import ru.lumastack.lumawork.ui.theme.AppCard
import ru.lumastack.lumawork.ui.theme.AppSurfaces
import ru.lumastack.lumawork.ui.theme.AppModalHeader
import ru.lumastack.lumawork.ui.theme.AppModalSheet
import ru.lumastack.lumawork.ui.theme.LocalAppDarkTheme
import ru.lumastack.lumawork.ui.shell.AppHeaderActions

@Composable
internal fun RequestLoadingTitle(
    isLoading: Boolean,
    modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current,
    text: String = "Детали",
) {
    if (!isLoading) {
        Text(text, modifier, style = style, textAlign = TextAlign.Center)
        return
    }
    val transition = rememberInfiniteTransition(label = "request-details-loading")
    val phase by transition.animateFloat(-1f, 2f,
        infiniteRepeatable(tween(1550, easing = LinearEasing), RepeatMode.Restart), label = "title-shimmer")
    val color = LocalContentColor.current
    Text(text, modifier.semantics { stateDescription = "Загрузка: $text" }
        .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
        .drawWithCache {
            val colors = listOf(color.copy(alpha = .55f), color, color.copy(alpha = .55f))
            onDrawWithContent {
                drawContent()
                val width = size.width.coerceAtLeast(1f)
                val x = width * phase
                val brush = Brush.linearGradient(colors, Offset(x - width / 2, 0f), Offset(x + width / 2, 0f))
                drawRect(brush, blendMode = BlendMode.SrcIn)
            }
        }, color = Color.White, style = style, textAlign = TextAlign.Center)
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun RequestsDetailContent(request: SimpleOneRequest, state: SimpleOneUiState, actions: RequestsActions,
    comments: ClientPersonalCommentsController, session: AppSession, repository: SimpleOneRepository, json: Json,
    onOpenTerminal: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val data = remember(request) { RequestDetailsData(request) }
    val reference = remember(json) { RequestReferenceApi(BuildConfig.API_ORIGIN, json) }
    var notice by remember(request.id) { mutableStateOf<String?>(null) }
    val copySnackbar = remember(request.id) { SnackbarHostState() }
    var copyFeedbackRevision by remember(request.id) { mutableIntStateOf(0) }
    LaunchedEffect(copyFeedbackRevision) {
        if (copyFeedbackRevision > 0) copySnackbar.showSnackbar("Ткст скопирован")
    }
    var companyTIN by rememberSaveable(request.id) { mutableStateOf<String?>(null) }
    var historyPresented by rememberSaveable(request.id) { mutableStateOf(false) }
    val historyTerminal = request.terminalId.ifBlank { data.value("ID терминал", "ID терминала") }
    var callSettings by remember { mutableStateOf(CallService.cached(context)) }
    LaunchedEffect(session.token, request.id) {
        callSettings = CallService.refresh(context, session.token)
    }
    var browser by remember(request.id) { mutableStateOf<Pair<String, String>?>(null) }
    val copy: (String) -> Unit = { text ->
        (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Заявка", text))
    }
    fun copyChatQuestion(message: String) {
        copy(message)
        copyFeedbackRevision++
    }
    fun openExternal(primary: String, fallback: String = "") {
        fun launch(url: String): Boolean {
            if (url.isBlank()) return false
            return try { context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri())); true }
                catch (_: android.content.ActivityNotFoundException) { false }
        }
        if (!launch(primary) && !launch(fallback)) notice = "Не удалось открыть приложение чата."
    }
    val showsEquipment = request.source == SimpleOneRequestSource.Active && request.sysId.isNotBlank()
    val hidesEquipment = remember(request.id) { mutableStateOf(false) }
    val scrollConnection = remember(hidesEquipment) {
        object : NestedScrollConnection {
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && consumed.y != 0f) hidesEquipment.value = consumed.y < 0
                return Offset.Zero
            }
        }
    }
    AppHeaderActions(title = { RequestLoadingTitle(state.isDetailLoading) }) {
        val fields = mapOf("number" to request.number, "model" to data.model,
            "pos" to data.value("Оборудование POS"), "pin" to data.value("Оборудование Pin Pad"))
        val external = listOf(request.incomingNumber, data.value("Номер заявки Мультикарты"), request.shortDescription)
            .firstOrNull { it.trim().matches(Regex("SUTSPROD-[0-9]{4,}")) }
        val numbers = CallRecipient.entries.associateWith { recipient ->
            external?.let { multicardNumber(historyTerminal, it, recipient, data.type, fields, callSettings) }
        }
        val tint = MaterialTheme.colorScheme.primary
        Row(Modifier.background(AppSurfaces.card, RoundedCornerShape(50)), verticalAlignment = Alignment.CenterVertically) {
            if (numbers.values.any { it != null }) {
                var expanded by remember(request.id, external, historyTerminal) { mutableStateOf(false) }
                fun dial(recipient: CallRecipient) {
                    expanded = false
                    val number = numbers[recipient] ?: return
                    val uri = android.net.Uri.parse("tel:$number")
                    if (uri.schemeSpecificPart == number) {
                        try {
                            context.startActivity(Intent(Intent.ACTION_DIAL, uri))
                            return
                        } catch (_: android.content.ActivityNotFoundException) {
                            // No dialer installed.
                        } catch (_: SecurityException) {
                            // Dialer access restricted.
                        }
                    }
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("Телефон", number))
                    notice = "Номер скопирован. Вставьте его в звонилку и проверьте паузы перед звонком."
                }
                Box {
                    IconButton(onClick = { expanded = true }) {
                        Icon(Icons.Filled.Call, "Позвонить", Modifier.size(22.dp), tint)
                    }
                    DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
                        if (numbers[CallRecipient.Merchant] != null) {
                            DropdownMenuItem(text = { Text("Звонок в ТСП") }, onClick = { dial(CallRecipient.Merchant) })
                        }
                        if (numbers[CallRecipient.Coordinator] != null) {
                            DropdownMenuItem(text = { Text("Звонок координатору") }, onClick = { dial(CallRecipient.Coordinator) })
                        }
                    }
                }
                VerticalDivider(Modifier.height(18.dp), color = tint.copy(alpha = .25f))
            }
            IconButton(onClick = { historyPresented = true },
                enabled = state.isAuthorized && normalizeHistoryTerminalId(historyTerminal).isNotEmpty()) {
                Icon(RequestDetailIcons.History, "История выездов", Modifier.size(22.dp), tint)
            }
        }
    }
    val personalComment = remember(request, comments, comments.comments) { comments.commentFor(request) }
    val commentContent: (@Composable () -> Unit)? = if (personalComment == null) null else {
        { ClientPersonalCommentBlock(personalComment, onEdit = if (comments.canEdit(request)) ({ comments.openEditor(request) }) else null) }
    }
    Box(Modifier.fillMaxSize().then(if (showsEquipment) Modifier.nestedScroll(scrollConnection) else Modifier)) {
        RequestDetailsBody(request, data, onCopy = copy, onOpenTerminal = onOpenTerminal,
            bottomPadding = if (showsEquipment) 80.dp else 14.dp,
            personalComment = commentContent, onFieldClick = { field ->
                when (field.title) {
                    "ИНН ТСП" -> companyTIN = normalizedClientCommentTIN(field.value).takeIf(String::isNotEmpty)
                    else -> copy(field.value)
                }
            }, beforeSections = {
                state.detailErrorMessage?.let { message -> item("detail-error") { Text(message, color = MaterialTheme.colorScheme.error) } }
                notice?.let { message -> item("notice") { Text(message, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyMedium) } }
            }) {
            if (data.showsEvotorDrivers) item("drivers") { EvotorDriverActions(reference, session, state.isOffline, open = { openExternal(it) }) }
            if (data.showsChatQuestions) item("chat") {
                RequestActionsCard("Вопросы в чат", "Текст заявки скопируется автоматически") {
                    RequestActionButton("КА и пин", "Скопировать текст", Icons.Default.Email,
                        trailingIcon = RequestDetailIcons.Copy) {
                        copyChatQuestion(data.kaAndPinMessage)
                    }
                    RequestActionButton("Активация ОФД", "Скопировать текст", Icons.Default.CheckCircle,
                        trailingIcon = RequestDetailIcons.Copy) {
                        copyChatQuestion(data.ofdMessage)
                    }
                    RequestActionButton("Код автореги", "Скопировать текст и открыть Telegram", Icons.AutoMirrored.Filled.Send) {
                        copyChatQuestion(data.autoregMessage); openExternal(BuildConfig.TELEGRAM_APP_URL, BuildConfig.TELEGRAM_WEB_URL)
                    }
                    Text("Скопированный текст можно вставить в нужный чат и отправить.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            item("manager") {
                RequestActionsCard("Вопрос Менеджеру", "Текст заявки скопируется автоматически") {
                    RequestActionButton("Вопрос Менеджеру", "Скопировать текст для отправки менеджеру", Icons.Default.Person,
                        trailingIcon = RequestDetailIcons.Copy) {
                        copyChatQuestion(data.managerMessage)
                    }
                }
            }
        }
        RequestBottomActions(showsEquipment, hidesEquipment, state.isAuthorized && !state.isOffline, copySnackbar) {
            scope.launch {
                val auth = actions.browserAuthKey()
                if (auth == null) notice = "Войдите в SimpleOne, чтобы выдать оборудование."
                else browser = "https://sd.servionica.ru/record/itsm_request/".toHttpUrl().newBuilder().addPathSegment(request.sysId).build().toString() to auth
            }
        }
    }
    if (historyPresented) TerminalRequestHistoryDialog(
        terminalId = historyTerminal, ownerUserId = session.user.id,
        sessionFingerprint = state.snapshot.sessionFingerprint, repository = repository,
        offline = state.isOffline, authorized = state.isAuthorized, onDismiss = { historyPresented = false },
    )
    browser?.let { (url, auth) -> RequestsBrowser(url, auth) { browser = null; actions.onOpenRequest(request) } }
    companyTIN?.let { CompanyLookupDialog(it, session, reference, state.isOffline) { companyTIN = null } }
}

// Only the overlay reads the scroll direction. The list keeps its composition while the button moves.
@Composable
private fun BoxScope.RequestBottomActions(
    showsEquipment: Boolean,
    hidden: State<Boolean>,
    enabled: Boolean,
    copySnackbar: SnackbarHostState,
    onIssueEquipment: () -> Unit,
) {
    val visible = showsEquipment && !hidden.value
    AnimatedVisibility(visible = visible, modifier = Modifier.align(Alignment.BottomCenter),
        enter = fadeIn() + slideInVertically { it }, exit = fadeOut() + slideOutVertically { it }) {
        Surface(color = AppSurfaces.panel) {
            Column {
                HorizontalDivider(color = MaterialTheme.colorScheme.primary.copy(alpha = .16f))
                AppButton(onClick = onIssueEquipment, enabled = enabled,
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary, contentColor = Color.White),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = AppContentHorizontalPadding, vertical = 8.dp).heightIn(min = 52.dp)) {
                    Icon(RequestDetailIcons.Browser, null, Modifier.size(20.dp))
                    Spacer(Modifier.width(10.dp))
                    Text("Выдача оборудования", style = MaterialTheme.typography.titleMedium)
                }
            }
        }
    }
    SnackbarHost(copySnackbar, Modifier.align(Alignment.BottomCenter)
        .padding(bottom = if (visible) 80.dp else 0.dp))
}

@Composable
internal fun RequestDetailsBody(
    request: SimpleOneRequest,
    data: RequestDetailsData,
    onCopy: (String) -> Unit,
    onOpenTerminal: ((String) -> Unit)? = null,
    bottomPadding: androidx.compose.ui.unit.Dp = 14.dp,
    personalComment: (@Composable () -> Unit)? = null,
    onFieldClick: (RequestDetailField) -> Unit = { onCopy(it.value) },
    beforeSections: LazyListScope.() -> Unit = {},
    afterSections: LazyListScope.() -> Unit = {},
) {
    var barcode by rememberSaveable(request.id) { mutableStateOf<String?>(null) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = AppContentHorizontalPadding, end = AppContentHorizontalPadding, top = 14.dp, bottom = bottomPadding),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item("header", contentType = "header") { RequestDetailsHeader(data, onCopy, onOpenTerminal) }
        beforeSections()
        if (personalComment != null) item("comment") { personalComment() }
        items(data.sections, key = { it.id }, contentType = { "section" }) { section ->
            RequestDetailsSection(request.id, section, onCopy) { field ->
                if (field.title.startsWith("S/N")) barcode = field.value else onFieldClick(field)
            }
        }
        afterSections()
    }
    barcode?.let { ru.lumastack.lumawork.ui.backpack.SerialBarcodeSheet(it) { barcode = null } }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RequestDetailsHeader(data: RequestDetailsData, onCopy: (String) -> Unit, onOpenTerminal: ((String) -> Unit)?) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val sla = data.sla()
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(11.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SelectionContainer(Modifier.weight(1f)) {
                Text(data.number, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            }
            IconButton(onClick = { onCopy(data.number) }, modifier = Modifier.size(32.dp)) {
                Icon(RequestDetailIcons.Copy, "Скопировать номер заявки", Modifier.size(20.dp), tint = muted)
            }
        }
        if (sla != null) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(sla.remainingText, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold,
                color = if (sla.isOverdue) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
            LinearProgressIndicator(progress = { sla.progress }, modifier = Modifier.weight(1f).height(4.dp),
                color = if (sla.isOverdue) MaterialTheme.colorScheme.error else muted.copy(alpha = .95f),
                trackColor = muted.copy(alpha = .18f), gapSize = 0.dp, drawStopIndicator = {})
            Text("SLA", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold, color = muted)
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            RequestHeaderMetric(RequestDetailIcons.Alarm, data.deadlineText)
            RequestHeaderMetric(RequestTypeIcons.forType(data.type), closedRequestTypeTitle(data.type))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.Top) {
                Text("TID", Modifier.width(31.dp), style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold, color = muted)
                Text(data.terminal, Modifier.weight(1f).then(if (data.terminal.isNotBlank()) Modifier.combinedClickable(
                    onClick = { onCopy(data.terminal) }, onClickLabel = "Скопировать ID терминала",
                    onLongClick = onOpenTerminal?.let { open -> { open(data.terminal) } }, onLongClickLabel = "Открыть складские заявки") else Modifier),
                    style = MaterialTheme.typography.bodyLarge, fontSize = 19.sp, fontWeight = FontWeight.Medium,
                    color = if (data.terminal.isNotBlank()) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                    textDecoration = if (data.terminal.isNotBlank()) TextDecoration.Underline else null)
            }
        }
    }
}

@Composable
private fun RequestHeaderMetric(icon: ImageVector, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.Top) {
        Icon(icon, null, Modifier.size(21.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        SelectionContainer { Text(value, style = MaterialTheme.typography.bodyLarge, fontSize = 19.sp, fontWeight = FontWeight.Medium) }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RequestDetailsSection(requestID: String, section: RequestDetailSection, onCopy: (String) -> Unit,
    onFieldClick: (RequestDetailField) -> Unit) {
    var expanded by rememberSaveable(requestID, section.id) { mutableStateOf(section.id in listOf("task", "closureCode", "resolution")) }
    val haptics = LocalHapticFeedback.current
    val fill = if (LocalAppDarkTheme.current) Color(.10f, .12f, .14f, .86f) else Color.White.copy(alpha = .84f)
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp), color = fill,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = .16f)), shadowElevation = 2.dp) {
        Column(Modifier.animateContentSize().padding(horizontal = 15.dp, vertical = if (expanded) 16.dp else 15.dp),
            verticalArrangement = Arrangement.spacedBy(if (expanded) 15.dp else 0.dp)) {
            Row(Modifier.fillMaxWidth().clickable {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                expanded = !expanded
            }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(section.title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Icon(if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                    if (expanded) "Свернуть ${section.title}" else "Развернуть ${section.title}",
                    Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (expanded) Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                if (section.fields.isEmpty()) Text("Нет данных", fontSize = 18.sp, color = MaterialTheme.colorScheme.onSurface)
                section.fields.forEach { field ->
                    val link = field.title in listOf("Адрес", "ИНН ТСП", "Телефон") || field.title.startsWith("S/N") || section.id == "equipment"
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (field.title.isNotBlank()) SelectionContainer {
                            Text("${field.title}:", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        val text: @Composable () -> Unit = {
                            Text(field.value, style = MaterialTheme.typography.bodyLarge, fontSize = 18.sp, fontWeight = FontWeight.Medium,
                                modifier = if (field.title == "Адрес") Modifier.fillMaxWidth().requestAddressActions(field.value)
                                else if (link) Modifier.fillMaxWidth().combinedClickable(onClick = { onFieldClick(field) },
                                    onLongClick = { onCopy(field.value) }) else Modifier,
                                textDecoration = if (link) TextDecoration.Underline else null,
                                color = if (link) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                        }
                        if (link) text() else SelectionContainer { text() }
                    }
                }
            }
        }
    }
}

@Composable
private fun RequestActionsCard(title: String, caption: String? = null, content: @Composable ColumnScope.() -> Unit) {
    AppCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.titleLarge)
                caption?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            content()
        }
    }
}

@Composable
private fun RequestActionButton(title: String, subtitle: String, icon: ImageVector,
    trailingIcon: ImageVector = RequestDetailIcons.External, onClick: () -> Unit) {
    AppButton(onClick, Modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(icon, null, Modifier.size(28.dp), tint = MaterialTheme.colorScheme.primary)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(trailingIcon, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
private fun EvotorDriverActions(api: RequestReferenceApi, session: AppSession, offline: Boolean, open: (String) -> Unit) {
    val context = LocalContext.current
    val cache = remember(session.user.id) { context.getSharedPreferences("request-driver-links", Context.MODE_PRIVATE) }
    val key = remember(session.user.id) { java.security.MessageDigest.getInstance("SHA-256").digest(session.user.id.toByteArray()).joinToString("") { "%02x".format(it) } }
    var links by remember(key) { mutableStateOf(cache.getString("$key-aisino", AISINO_DEFAULT).orEmpty() to cache.getString("$key-pax", PAX_DEFAULT).orEmpty()) }
    var error by remember { mutableStateOf<String?>(null) }
    var qrTitle by rememberSaveable { mutableStateOf<String?>(null) }
    var qrUrl by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(api, session.token, offline) {
        if (!offline) try {
            links = api.drivers(session.token)
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { cache.edit { putString("$key-aisino", links.first); putString("$key-pax", links.second) } }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { error = "Не удалось обновить ссылки драйверов. Показаны сохранённые." }
    }
    RequestActionsCard("Драйвер Эвотор") {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val drivers = listOf("Драйвер Aisino" to links.first, "Драйвер PAX" to links.second)
            val showQr: (String, String) -> Unit = { title, url -> qrTitle = title; qrUrl = url }
            if (maxWidth < 280.dp * LocalDensity.current.fontScale) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    drivers.forEach { (title, url) ->
                        EvotorDriverCard(title, url, open, { showQr(title, url) }, Modifier.fillMaxWidth())
                    }
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    drivers.forEach { (title, url) ->
                        EvotorDriverCard(title, url, open, { showQr(title, url) }, Modifier.weight(1f))
                    }
                }
            }
        }
        error?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
    qrUrl?.let { url ->
        DriverQrSheet(qrTitle.orEmpty(), url) { qrUrl = null; qrTitle = null }
    }
}

@Composable
private fun EvotorDriverCard(title: String, url: String, open: (String) -> Unit, showQr: () -> Unit, modifier: Modifier) {
    AppCard(modifier, shape = RoundedCornerShape(20.dp)) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(Triple("Открыть", RequestDetailIcons.External, { open(url) }),
                    Triple("QR-код", RequestDetailIcons.QrCode, showQr)).forEachIndexed { index, (label, icon, action) ->
                    AppButton(onClick = action, enabled = url.isNotBlank(), modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (index == 0) MaterialTheme.colorScheme.primary.copy(alpha = .12f) else AppSurfaces.subpanel,
                            contentColor = if (index == 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant),
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 10.dp)) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Icon(icon, null, Modifier.size(24.dp))
                            Text(label, style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DriverQrSheet(title: String, url: String, onDismiss: () -> Unit) {
    val qr by produceState<Result<ImageBitmap>?>(null, url) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            runCatching {
                com.journeyapps.barcodescanner.BarcodeEncoder()
                    .encodeBitmap(url, com.google.zxing.BarcodeFormat.QR_CODE, 768, 768).asImageBitmap()
            }
        }
    }
    AppModalSheet(onDismiss, maxWidth = 480.dp) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
            AppModalHeader(title, onDismiss)
            Text("Отсканируйте QR-код, чтобы открыть ссылку на драйвер", textAlign = TextAlign.Center,
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Box(Modifier.widthIn(max = 320.dp).fillMaxWidth().aspectRatio(1f).background(Color.White), contentAlignment = Alignment.Center) {
                val bitmap = qr?.getOrNull()
                when {
                    bitmap != null -> Image(bitmap, "QR-код: $title", Modifier.fillMaxSize(), filterQuality = FilterQuality.None)
                    qr == null -> CircularProgressIndicator()
                    else -> Text("Не удалось создать QR-код", Modifier.padding(16.dp), color = Color.Black, textAlign = TextAlign.Center)
                }
            }
            SelectionContainer { Text(url, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center) }
        }
    }
}

@Composable
private fun CompanyLookupDialog(tin: String, session: AppSession, api: RequestReferenceApi, offline: Boolean, onDismiss: () -> Unit) {
    var fields by remember(tin) { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    LaunchedEffect(tin, revision) {
        loading = true; error = null
        try { if (offline) error("Для получения данных организации требуется подключение к сети."); fields = api.company(tin, session.token) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { error = failure.message ?: "Не удалось получить данные организации." }
        finally { loading = false }
    }
    AppFormDialog("Организация • $tin", onDismiss, if (error != null) "Повторить" else "Готово",
        { if (error != null) revision++ else onDismiss() }, confirmEnabled = !loading, errorMessage = error) {
        if (loading) item { CircularProgressIndicator() }
        if (!loading && error == null && fields.none { it.first == "ИНН" }) {
            item { ReferenceField("ИНН", tin) }
        }
        items(fields) { (title, value) -> ReferenceField(title, value) }
    }
}

@Composable
internal fun WarehouseRequestsDialog(terminal: String, repository: SimpleOneRepository, owner: String, offline: Boolean, onDismiss: () -> Unit) {
    var records by remember(terminal) { mutableStateOf<List<SimpleOneRequest>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    LaunchedEffect(terminal, revision) {
        loading = true; error = null
        try { if (offline) error("Войдите в SimpleOne для поиска складских заявок."); records = repository.warehouseRequests(owner, terminal) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { error = failure.message ?: "Не удалось загрузить складские заявки." }
        finally { loading = false }
    }
    AppFormDialog("Складские", onDismiss, if (error != null) "Повторить" else "Готово",
        { if (error != null) revision++ else onDismiss() }, confirmEnabled = !loading, errorMessage = error) {
        item { ReferenceField("ID терминала", terminal.substringBefore(',').trim()) }
        if (loading) item { CircularProgressIndicator() }
        if (!loading && error == null && records.isEmpty()) item { Text("Складская заявка не найдена") }
        records.forEach { request ->
            item(key = request.id) { Card { Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(request.incomingNumber.ifBlank { request.number }, style = MaterialTheme.typography.titleMedium)
                ReferenceField("Статус", request.state)
                ReferenceField("Зарегистрирована", request.registeredAt)
                ReferenceField("Исполнитель", request.assignedUser)
                ReferenceField("Группа", request.assignmentGroup)
                requestInformation(request).forEach { (title, value) -> ReferenceField(title, value) }
            } } }
        }
    }
}
@Composable private fun ReferenceField(title: String, value: String) {
    if (value.isBlank()) return
    SelectionContainer {
        Column {
            Text(title, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, style = MaterialTheme.typography.bodyMedium)
        }
    }
}
private const val AISINO_DEFAULT = "https://market.evotor.ru/store/apps/43419d26-13cb-4f63-8b52-7ede7dbbc439"
private const val PAX_DEFAULT = "https://market.evotor.ru/store/apps/834b8dbb-2680-40cd-b1ff-98351f5f32e5#discussion-anchor"

/** Small outline symbols matching the iOS detail controls without an icons dependency. */
internal object RequestDetailIcons {
    val History = outline("History", "M3 11A9 9 0 1 1 5 18 M3 4V11H10 M12 7V12L15 14")
    val Filter = outline("Filter", "M3 6H21 M6 12H18 M9 18H15")
    val Copy = outline("Copy", "M8 5V2H21V17H18 M3 7H16V22H3Z")
    val Alarm = outline("Alarm", "M5 3L2 6 M19 3L22 6 M6 20L4 22 M18 20L20 22 M12 7V12L15 14 M21 12A9 9 0 1 1 3 12A9 9 0 1 1 21 12")
    val Sync = outline("Sync", "M20 8A8 8 0 0 0 6 5L3 8 M3 3V8H8 M4 16A8 8 0 0 0 18 19L21 16 M16 16H21V21")
    val External = outline("External", "M6 18L18 6 M6 6H18V18")
    val Browser = outline("Browser", "M22 12A10 10 0 1 1 2 12A10 10 0 1 1 22 12 M16 8L14 14L8 16L10 10Z")
    val Download = outline("Download", "M12 2V15 M7 10L12 15L17 10 M5 6H2V22H22V6H19")
    val QrCode = outline("QrCode", "M3 3H9V9H3Z M15 3H21V9H15Z M3 15H9V21H3Z M6 6H6.01 M18 6H18.01 M6 18H6.01 M15 15H18V18H21V21H18 M21 15V15.01 M15 18V21")
    private fun outline(name: String, path: String) = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
        addPath(androidx.compose.ui.graphics.vector.PathParser().parsePathString(path).toNodes(),
            fill = null, stroke = androidx.compose.ui.graphics.SolidColor(Color.Black), strokeLineWidth = 1.8f,
            strokeLineCap = androidx.compose.ui.graphics.StrokeCap.Round, strokeLineJoin = androidx.compose.ui.graphics.StrokeJoin.Round)
    }.build()
}

internal val LocalRequestAddressMaps = androidx.compose.runtime.staticCompositionLocalOf { true }

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun Modifier.requestAddressActions(address: String): Modifier {
    if (address.isBlank()) return this
    val context = LocalContext.current
    var copied by remember(address) { mutableStateOf(false) }
    if (copied) {
        androidx.compose.ui.window.Popup(alignment = Alignment.TopCenter) {
            Snackbar(Modifier.padding(12.dp)) { Text("Адрес скопирован") }
        }
        LaunchedEffect(address) {
            kotlinx.coroutines.delay(1800)
            copied = false
        }
    }
    var showMap by remember(address) { mutableStateOf(false) }
    val allowMaps = LocalRequestAddressMaps.current
    if (allowMaps && showMap) {
        val url = "https://yandex.ru/maps/".toHttpUrl().newBuilder()
            .addQueryParameter("text", normalizedClosedAddress(address, forMap = true)).addQueryParameter("z", "16").build()
        HomeRouteBrowser(url.toString()) { showMap = false }
    }
    return combinedClickable(
        onClickLabel = "Скопировать адрес",
        onClick = {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Адрес", address))
            copied = true
        },
        onLongClickLabel = if (allowMaps) "Открыть Яндекс Карты" else null,
        onLongClick = if (allowMaps) ({ showMap = true }) else null,
    )
}
