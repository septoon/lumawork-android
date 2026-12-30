package ru.lumastack.lumawork.ui.requests

import ru.lumastack.lumawork.ui.theme.AppContentHorizontalPadding
import ru.lumastack.lumawork.ui.shell.AppHeaderBackHandler as BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.material3.Icon
import androidx.compose.material3.TextButton
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.MaterialTheme
import ru.lumastack.lumawork.ui.theme.AppTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ru.lumastack.lumawork.R
import ru.lumastack.lumawork.domain.simpleone.ActiveRequestsSortOrder
import ru.lumastack.lumawork.domain.simpleone.ActiveRequestsStatusFilter
import ru.lumastack.lumawork.domain.simpleone.RequestsMode
import ru.lumastack.lumawork.domain.simpleone.SimpleOneRequest
import ru.lumastack.lumawork.domain.simpleone.ActiveRequestsIndex
import ru.lumastack.lumawork.ui.adaptive.AppWidthClass
import ru.lumastack.lumawork.ui.simpleone.SimpleOneUiState
import ru.lumastack.lumawork.ui.theme.AppButton
import ru.lumastack.lumawork.ui.theme.AppCard
import ru.lumastack.lumawork.ui.theme.AppPanel

data class RequestsActions(
    val onUsernameChange: (String) -> Unit,
    val onPasswordChange: (String) -> Unit,
    val onSignIn: () -> Unit,
    val onRefresh: () -> Unit,
    val onRefreshActive: () -> Unit,
    val onRefreshAnalytics: () -> Unit,
    val onSignOut: () -> Unit,
    val onSearchQueryChange: (String) -> Unit,
    val onStatusFilterChange: (ActiveRequestsStatusFilter) -> Unit,
    val onSortOrderChange: (ActiveRequestsSortOrder) -> Unit,
    val onModeChange: (RequestsMode) -> Unit,
    val onOpenRequest: (SimpleOneRequest) -> Unit,
    val onCloseRequest: () -> Unit,
    val onInitialLoad: () -> Unit = {},
    val onDismissConnection: () -> Unit = {},
    val onRefreshClosed: () -> Unit = {},
    val onRefreshWholeArchive: () -> Unit = {},
    val onImportArchive: (Long, ByteArray) -> Unit = { _, _ -> },
    val onExportArchive: suspend (Long, suspend (ByteArray) -> Unit) -> Unit = { _, _ -> },
    val onCleanupArchive: (ru.lumastack.lumawork.domain.requests.ClosedRequestsPeriod?) -> Unit = {},
    val browserAuthKey: suspend () -> String? = { null },
    val onResolveCurrentUser: () -> Unit = {},
    val onSignInIdentityOnly: () -> Unit = {},
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RequestsScreen(
    state: SimpleOneUiState,
    widthClass: AppWidthClass,
    actions: RequestsActions,
    modifier: Modifier = Modifier,
    mapOwner: String = "",
    warehouseAddress: String? = null,
    toolbar: @Composable () -> Unit = {},
    personalComment: @Composable (SimpleOneRequest) -> Unit = {},
    onOpenTerminal: (String) -> Unit = {},
    detail: @Composable (SimpleOneRequest) -> Unit = { request ->
        SimpleOneRequestDetailContent(request, widthClass, state.isDetailLoading, state.detailErrorMessage, actions.onCloseRequest)
    },
) {
    val selected = state.selectedRequest.takeIf { state.isAuthorized }
    var mapOpen by remember(mapOwner, state.isAuthorized, state.mode) { mutableStateOf(false) }
    val active = if (state.mode == RequestsMode.Active) activeResults(state) else null
    val listState = rememberLazyGridState()
    val savedLists = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
    val showsDetailPane = widthClass == AppWidthClass.Expanded && selected != null
    val listWidthClass = if (showsDetailPane) AppWidthClass.Compact else widthClass
    BackHandler(enabled = selected != null, onBack = actions.onCloseRequest)
    val list: @Composable () -> Unit = {
        if (state.mode == RequestsMode.Closed) {
            savedLists.SaveableStateProvider("closed") {
            val refreshState = rememberPullToRefreshState()
            var manualRefresh by remember { mutableStateOf(false) }
            LaunchedEffect(state.isClosedLoading) { if (!state.isClosedLoading) manualRefresh = false }
            PullToRefreshBox(isRefreshing = manualRefresh && state.isClosedLoading, state = refreshState, onRefresh = {
                if (!state.isOffline && state.isAuthorized && !state.isClosedLoading && !state.isRestoringClosedArchive) {
                    manualRefresh = true
                    actions.onRefreshClosed()
                }
            }) {
                ClosedRequestsContent(state.closedArchiveItems.takeIf { state.isAuthorized }.orEmpty(), state.searchQuery, actions.onSearchQueryChange,
                    state.isClosedLoading || state.isRestoringClosedArchive, state.hasLoadedClosedArchive, state.isOffline, state.isAuthorized,
                    actions.onOpenRequest, onOpenTerminal, personalComment = personalComment, widthClass = listWidthClass,
                    loadingText = if (state.isRestoringClosedArchive) "Открываю локальный архив…" else state.closedSyncProgressText)
            }
            }
        } else RequestsListContent(state, requireNotNull(active), listWidthClass, actions, listState, personalComment, onOpenTerminal,
            onMap = { mapOpen = true })
    }
    if (mapOpen && active != null) {
        Box(modifier.fillMaxSize()) {
            RequestsMapScreen(active.visible, mapOwner, warehouseAddress, selected == null, { mapOpen = false }) { request ->
                RequestCard(request, false, { actions.onOpenRequest(request) }, onOpenTerminal, personalComment,
                    compact = false, isHydrating = request.id in state.hydratingRequestIds)
            }
            if (selected != null) Surface(Modifier.fillMaxSize()) { detail(selected) }
        }
        return
    }
    Column(modifier.fillMaxSize()) {
        if (selected == null || widthClass == AppWidthClass.Expanded) toolbar()
        if (showsDetailPane) {
            Row(Modifier.fillMaxSize().padding(horizontal = AppContentHorizontalPadding, vertical = 16.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                AppPanel(Modifier.weight(.43f).fillMaxHeight()) { list() }
                AppPanel(Modifier.weight(.57f).fillMaxHeight()) {
                    detail(selected)
                }
            }
        } else if (selected != null) detail(selected) else list()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RequestsListContent(
    state: SimpleOneUiState,
    results: ActiveRequestsIndex.Result,
    widthClass: AppWidthClass,
    actions: RequestsActions,
    gridState: LazyGridState,
    personalComment: @Composable (SimpleOneRequest) -> Unit = {},
    onOpenTerminal: (String) -> Unit = {},
    onMap: () -> Unit,
) {
    val columns = when (widthClass) {
        AppWidthClass.Compact -> 1
        AppWidthClass.Medium -> 2
        AppWidthClass.Expanded -> 2
    }
    val visibleRequests = results.visible
    var manualRefresh by remember { mutableStateOf(false) }
    LaunchedEffect(state.isRefreshingActive) { if (!state.isRefreshingActive) manualRefresh = false }

    PullToRefreshBox(
        isRefreshing = manualRefresh && state.isAuthorized && state.isRefreshingActive,
        onRefresh = {
            if (state.isAuthorized && !state.isOffline && !state.isRefreshingActive) {
                manualRefresh = true
                actions.onRefreshActive()
            }
        },
        modifier = Modifier.widthIn(max = 1120.dp).fillMaxSize(),
    ) {
        if (state.isAuthorized && !state.isRefreshingActive && visibleRequests.isEmpty()) {
            Column(Modifier.fillMaxSize().padding(horizontal = AppContentHorizontalPadding, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                RequestsSearchAndFilters(state, results, actions, onMap)
                if (state.snapshot.updatedAtEpochMillis == null && !state.isOffline) {
                    AppButton(onClick = actions.onRefreshActive) { Text("Загрузить активные заявки") }
                }
                ActiveRequestsEmptyState(Modifier.weight(1f).fillMaxWidth())
            }
            return@PullToRefreshBox
        }
        LazyVerticalGrid(
            state = gridState,
            columns = GridCells.Fixed(columns),
            contentPadding = PaddingValues(horizontal = AppContentHorizontalPadding, vertical = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            if (!state.isAuthorized) {
                item(key = "connection", span = { GridItemSpan(maxLineSpan) }) {
                    SimpleOneConnectionCard(state = state, actions = actions)
                }
            }

            item(key = "search-and-filters", span = { GridItemSpan(maxLineSpan) }) {
                RequestsSearchAndFilters(state, results, actions, onMap)
            }

            if (visibleRequests.isEmpty()) {
                item(key = "empty", span = { GridItemSpan(maxLineSpan) }) {
                    EmptyRequestsCard(state)
                }
            } else {
                items(visibleRequests, key = SimpleOneRequest::id) { request ->
                    RequestCard(request, request.id == state.selectedRequest?.id, { actions.onOpenRequest(request) }, onOpenTerminal, personalComment, compact = columns > 1, isHydrating = request.id in state.hydratingRequestIds)
                }
            }
        }
    }
}

@Composable
internal fun ActiveRequestsEmptyState(modifier: Modifier = Modifier) {
    BoxWithConstraints(modifier) {
        val viewportHeight = maxHeight
        val imageSize = minOf(240.dp, viewportHeight * .65f)
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .heightIn(min = viewportHeight).padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(20.dp, Alignment.CenterVertically),
        ) {
            Image(
                painter = painterResource(R.drawable.active_requests_empty),
                contentDescription = null,
                modifier = Modifier.size(imageSize),
            )
            Text(
                text = "Активных заявок нет",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun activeResults(state: SimpleOneUiState): ActiveRequestsIndex.Result {
    val index = remember(state.activeRequests, state.sortOrder) {
        ActiveRequestsIndex(state.activeRequests, state.sortOrder)
    }
    return remember(index, state.searchQuery, state.statusFilter) {
        index.query(state.searchQuery, state.statusFilter)
    }
}

@Composable
private fun RequestsSearchAndFilters(
    state: SimpleOneUiState,
    results: ActiveRequestsIndex.Result,
    actions: RequestsActions,
    onMap: () -> Unit,
) {
    var statusMenuExpanded by remember { mutableStateOf(false) }
    val counts = results.counts
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (state.mode == RequestsMode.Active) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    TextButton(onClick = { statusMenuExpanded = true },
                        contentPadding = PaddingValues(vertical = 4.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(state.statusFilter.title, style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
                            Surface(shape = RoundedCornerShape(50),
                                color = MaterialTheme.colorScheme.primary.copy(alpha = .12f)) {
                                Text(results.visible.size.toString(), Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.primary)
                            }
                            Icon(Icons.Default.ArrowDropDown, contentDescription = "Выбрать статус",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    DropdownMenu(expanded = statusMenuExpanded,
                        onDismissRequest = { statusMenuExpanded = false }) {
                        ActiveRequestsStatusFilter.entries.forEach { filter ->
                            DropdownMenuItem(
                                text = { Text("${filter.title} · ${counts[filter] ?: 0}") },
                                trailingIcon = {
                                    if (state.statusFilter == filter) {
                                        Icon(Icons.Default.Check, contentDescription = "Выбрано")
                                    }
                                },
                                onClick = {
                                    actions.onStatusFilterChange(filter)
                                    statusMenuExpanded = false
                                },
                            )
                        }
                    }
                }
                if (state.isAuthorized && !ru.lumastack.lumawork.BuildConfig.LOCAL_ONLY) MapButton(onMap)
            }
        }
        AppTextField(
            value = state.searchQuery,
            onValueChange = actions.onSearchQueryChange,
            label = "Поиск по заявкам", search = true,
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun EmptyRequestsCard(state: SimpleOneUiState) {
    AppCard(
    ) {
        Text(
            text = when {
                state.isAuthorized && !state.isLoading -> "Активных заявок нет"
                !state.isAuthorized -> "После входа здесь появятся активные заявки."
                else -> "Загружаю заявки…"
            },
            modifier = Modifier.padding(20.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun SimpleOneConnectionCard(
    state: SimpleOneUiState,
    actions: RequestsActions,
) {
    AppCard(
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Вход в SimpleOne", style = MaterialTheme.typography.titleLarge)
            AppTextField(
                value = state.username,
                onValueChange = actions.onUsernameChange,
                label = "Логин",
                singleLine = true,
                enabled = !state.isLoading,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Text,
                    imeAction = ImeAction.Next,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
            AppTextField(
                value = state.password,
                onValueChange = actions.onPasswordChange,
                label = "Пароль",
                singleLine = true,
                enabled = !state.isLoading,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Password,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(onDone = { actions.onSignIn() }),
                modifier = Modifier.fillMaxWidth(),
            )
            AppButton(
                onClick = actions.onSignIn,
                enabled = !state.isLoading,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (state.isLoading) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        color = androidx.compose.material3.LocalContentColor.current,
                        strokeWidth = 2.dp,
                    )
                } else {
                    Text("Войти и загрузить")
                }
            }

            state.notice?.let {
                Text(it, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyMedium)
            }
            state.errorMessage?.let {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
private fun RequestCard(request: SimpleOneRequest, selected: Boolean, onClick: () -> Unit,
    onOpenTerminal: (String) -> Unit, personalComment: @Composable (SimpleOneRequest) -> Unit, compact: Boolean, isHydrating: Boolean) {
    val data = remember(request) { ru.lumastack.lumawork.domain.requests.RequestDetailsData(request) }
    val type = ru.lumastack.lumawork.domain.requests.closedRequestTypeTitle(data.type)
    RequestStatusCard(request.displayState, closed = false, onClick = onClick, compact = compact,
        border = if (selected) BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary) else null,
        slaRemaining = data.slaRemaining()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Column(Modifier.weight(1f)) {
                Text(data.number, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                if (data.number != request.number) Text(request.number, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Surface(shape = RoundedCornerShape(50), color = closedTypeColor(type)) {
                Text(type.ifBlank { "Тип не указан" }, Modifier.widthIn(max = if (compact) 110.dp else 150.dp).padding(horizontal = 10.dp, vertical = 4.dp),
                    color = androidx.compose.ui.graphics.Color.White, style = MaterialTheme.typography.labelSmall)
            }
        }
        if (request.contactPhone.isNotBlank()) RequestCardInfo("Телефон", request.contactPhone)
        RequestCardInfo("Заказчик", data.legalName.ifBlank { "Информация отсутствует" })
        Column {
            Text("Адрес", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(data.address.ifBlank { "Информация отсутствует" }, Modifier.requestAddressActions(data.address), style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 18.sp), fontWeight = FontWeight.SemiBold)
        }
        if (data.terminal.isNotBlank()) RequestTerminalRow(data.terminal, onOpenTerminal)
        if (isHydrating) RequestLoadingTitle(true, text = "Загружаю сведения…", style = MaterialTheme.typography.bodySmall)
        personalComment(request)
    }
}
@Composable
private fun RequestCardInfo(title: String, value: String) {
    ClosedCardRow(title, value)
}

@Composable
fun SimpleOneRequestDetailContent(
    request: SimpleOneRequest,
    widthClass: AppWidthClass,
    isLoading: Boolean,
    errorMessage: String?,
    onBack: () -> Unit,
    showBackButton: Boolean = false,
) {
    val data = remember(request) { ru.lumastack.lumawork.domain.requests.RequestDetailsData(request) }
    val context = androidx.compose.ui.platform.LocalContext.current
    val copy: (String) -> Unit = { value ->
        (context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager)
            .setPrimaryClip(android.content.ClipData.newPlainText("Заявка", value))
    }
    if (!showBackButton) ru.lumastack.lumawork.ui.shell.AppHeaderActions(title = { RequestLoadingTitle(isLoading) }) {}
    Column(Modifier.fillMaxSize()) {
        if (showBackButton) Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically) {
            ru.lumastack.lumawork.ui.shell.AppBackButton(onBack)
            RequestLoadingTitle(isLoading, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.size(48.dp))
        }
        RequestDetailsBody(request, data, onCopy = copy, beforeSections = {
            errorMessage?.let { message -> item("detail-error") { Text(message, color = MaterialTheme.colorScheme.error) } }
        })
    }
}
