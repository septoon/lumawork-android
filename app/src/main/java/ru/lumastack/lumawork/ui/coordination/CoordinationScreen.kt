package ru.lumastack.lumawork.ui.coordination

import ru.lumastack.lumawork.ui.requests.requestAddressActions
import ru.lumastack.lumawork.ui.requests.RequestTypeIcons
import ru.lumastack.lumawork.ui.requests.RequestsMapScreen
import ru.lumastack.lumawork.ui.requests.ownWarehouse
import ru.lumastack.lumawork.ui.requests.MapButton
import ru.lumastack.lumawork.ui.theme.AppContentHorizontalPadding
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import androidx.compose.foundation.clickable
import ru.lumastack.lumawork.ui.shell.AppHeaderBackHandler as BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import ru.lumastack.lumawork.R
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import ru.lumastack.lumawork.BuildConfig
import ru.lumastack.lumawork.data.coordination.CoordinationRepository
import ru.lumastack.lumawork.data.coordination.GroupClosedRequestsState
import ru.lumastack.lumawork.data.simpleone.SimpleOneRepository
import ru.lumastack.lumawork.domain.coordination.*
import ru.lumastack.lumawork.domain.model.AppSession
import ru.lumastack.lumawork.domain.simpleone.SimpleOneRequest
import ru.lumastack.lumawork.ui.adaptive.AppWidthClass
import ru.lumastack.lumawork.ui.requests.*
import ru.lumastack.lumawork.ui.simpleone.SimpleOneUiState
import ru.lumastack.lumawork.ui.theme.AppRefreshContainer
import ru.lumastack.lumawork.ui.shell.AppHeaderSegments
import ru.lumastack.lumawork.ui.shell.AppHeaderActions
import ru.lumastack.lumawork.ui.theme.AppCard

internal val LocalGroupArchiveRegion = androidx.compose.runtime.staticCompositionLocalOf<CoordinationRegion?> { null }

@Composable
fun CoordinationRoute(ownerUserId: String, startOffline: Boolean, simpleOneState: SimpleOneUiState,
    coordinationRepository: CoordinationRepository, simpleOneRepository: SimpleOneRepository, widthClass: AppWidthClass,
    modifier: Modifier = Modifier, session: AppSession? = null, requestsActions: RequestsActions? = null,
) {
    key(ownerUserId, session?.token, startOffline) {
        CoordinationRouteContent(ownerUserId, startOffline, simpleOneState, coordinationRepository, simpleOneRepository, widthClass, modifier, session, requestsActions)
    }
}

@Composable
private fun CoordinationRouteContent(owner: String, offline: Boolean, simpleOne: SimpleOneUiState,
    repository: CoordinationRepository, simpleOneRepository: SimpleOneRepository, width: AppWidthClass,
    modifier: Modifier, session: AppSession?, requestsActions: RequestsActions?,
) {
    val model: CoordinationViewModel = viewModel(key = "coordination-$owner-$offline", factory = CoordinationViewModel.factory(repository, simpleOneRepository, owner, offline))
    val state by model.state.collectAsStateWithLifecycle()
    val archive = repository.groupClosedRepository
    val profileRegion = LocalGroupArchiveRegion.current ?: coordinationRegionForProfileCity(session?.user?.profile?.city)
    val unscopedArchiveState = archive?.state?.collectAsStateWithLifecycle()?.value
    val archiveState = unscopedArchiveState?.takeIf { it.ownerUserId == owner && it.simpleOneUserId == simpleOne.snapshot.currentUser?.sysId && it.region == profileRegion } ?: GroupClosedRequestsState()
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val holder = rememberSaveableStateHolder()
    val json = remember { Json { ignoreUnknownKeys = true; encodeDefaults = true } }
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val user = simpleOne.snapshot.currentUser
    val canMap = !ru.lumastack.lumawork.BuildConfig.LOCAL_ONLY && state.isAuthorized && simpleOne.isAuthorized && state.selectedEngineerId != null &&
        state.simpleOneUserId == user?.sysId && !state.isArchiveOpen
    var mapOpen by remember(state.selectedEngineerId, state.region, canMap) { mutableStateOf(false) }
    // Keep the title when a refresh removes the engineer's last active request.
    val selectedEngineerName = remember(state.selectedEngineerId, state.region, state.simpleOneUserId) {
        coordinationEngineers(state.currentGroup?.requests.orEmpty())
            .firstOrNull { it.id == state.selectedEngineerId }?.name ?: "Заявки"
    }
    LaunchedEffect(user?.sysId, simpleOne.isAuthorized, simpleOne.isInitializing) {
        if (!simpleOne.isInitializing && user == null && simpleOne.isAuthorized && !offline) requestsActions?.onResolveCurrentUser?.invoke()
        model.activate(user?.sysId.orEmpty(), simpleOne.isAuthorized)
    }
    LaunchedEffect(state.isAuthorized, state.simpleOneUserId, archiveState.requiresAuthorization) {
        if (!offline && simpleOne.isAuthorized && ((!state.isAuthorized && state.simpleOneUserId.isNotBlank()) || archiveState.requiresAuthorization)) requestsActions?.onSignOut?.invoke()
    }
    LaunchedEffect(state.isArchiveOpen, user?.sysId, simpleOne.isAuthorized, profileRegion, lifecycle) {
        if (state.isArchiveOpen && archive != null) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            archive.activate(owner, user?.sysId.orEmpty(), simpleOne.isAuthorized, profileRegion, offline)
            while (true) { delay(60_000); if (!offline) archive.refresh() }
        }
    }
    val records = remember(state.snapshot, archiveState.records) {
        state.snapshot.regions.values.flatMap { it.requests } + state.snapshot.returnEquipment?.requests.orEmpty() + archiveState.records
    }
    val comments = session?.let { rememberClientPersonalCommentsController(ru.lumastack.lumawork.ui.requests.LocalClientPersonalCommentsRepository.current, offline, records) }
    var terminal by remember { mutableStateOf<String?>(null) }
    val copy: (String) -> Unit = { text ->
        (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Координация", text))
        if (Build.VERSION.SDK_INT < 33) scope.launch { snackbar.showSnackbar("Скопировано") }
    }
    if (state.selectedRequest == null && state.selectedEngineerId == null && !state.isArchiveOpen) {
        AppHeaderSegments(CoordinationSection.entries.map { it.title }, state.section.ordinal,
            { model.selectSection(CoordinationSection.entries[it]) }, actions = {
                IconButton(onClick = model::openArchive, enabled = state.isAuthorized && archive != null) {
                    Icon(painterResource(R.drawable.ic_nav_assignment), "Закрытые заявки группы")
                }
            })
    } else if (!mapOpen && state.selectedRequest == null && state.selectedEngineerId != null && !state.isArchiveOpen) {
        AppHeaderActions(title = {
            Text(selectedEngineerName, style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }) {
            IconButton(onClick = model::refresh, enabled = state.isAuthorized && !offline && !state.isLoading) {
                Icon(Icons.Default.Refresh, if (state.selectedEngineerId == CoordinationEngineer.UNASSIGNED_ID)
                    "Обновить заявки без назначения" else "Обновить заявки инженера")
            }
        }
    }
    BackHandler(state.selectedRequest != null || (!mapOpen && state.selectedEngineerId != null) || state.isArchiveOpen, model::back)
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        val selected = state.selectedRequest
        if (mapOpen && canMap) {
            val requests = remember(state.currentGroup, state.selectedEngineerId) { state.engineerRequests }
            val warehouse = ownWarehouse(session?.user?.profile?.routeWarehouseAddress, user.sysId, requests)
            RequestsMapScreen(requests, "$owner|${state.simpleOneUserId}", warehouse, selected == null, { mapOpen = false }) {
                CoordinationRequestCard(it, it.id in state.loadingStatusIds, false, { model.openRequest(it) }, copy)
            }
            if (selected != null) Surface(Modifier.fillMaxSize()) {}
        }
        if (selected != null && session != null && requestsActions != null && comments != null) {
            RequestsDetailContent(selected,
                simpleOne.copy(isOffline = offline, isAuthorized = state.isAuthorized, isDetailLoading = state.isDetailLoading, detailErrorMessage = state.detailErrorMessage),
                requestsActions.copy(onCloseRequest = model::back, onOpenRequest = { model.openRequest(it, force = true) }),
                comments, session, simpleOneRepository, json, onOpenTerminal = { terminal = it })
        } else if (selected != null) {
            SimpleOneRequestDetailContent(selected, width, state.isDetailLoading, state.detailErrorMessage, model::back)
        } else if (mapOpen && canMap) {
            // The map remains mounted under details to retain its camera and current card.
        } else if (state.isArchiveOpen) {
            holder.SaveableStateProvider("closed-group-${state.simpleOneUserId}-${profileRegion?.name}") {
                CoordinationGroupClosedContent("$owner-${state.simpleOneUserId}", archiveState, state.isAuthorized, offline, profileRegion,
                    onRefresh = { scope.launch { archive?.refresh(forceFull = true) } }, onOpen = { model.openRequest(it) }, copy = copy)
            }
        } else {
            Column(Modifier.widthIn(max = 1100.dp).fillMaxSize()) {
                if (simpleOne.isAuthorized && user == null) Column(Modifier.fillMaxWidth().padding(horizontal = AppContentHorizontalPadding, vertical = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    if (simpleOne.isResolvingUser || simpleOne.isLoading || simpleOne.isInitializing) { CircularProgressIndicator(); Text("Проверяю профиль SimpleOne…") }
                    else {
                        CoordinationMessage("Профиль SimpleOne недоступен", simpleOne.errorMessage ?: "Для открытия координации требуется подтверждённый профиль SimpleOne.")
                        TextButton(onClick = { requestsActions?.onResolveCurrentUser?.invoke() }, enabled = !offline) { Text("Повторить") }
                    }
                }
                else if (!state.isAuthorized) CoordinationMessage("SimpleOne не подключён", "Войдите в SimpleOne на экране «Заявки», затем вернитесь в координацию.", Modifier.padding(horizontal = AppContentHorizontalPadding, vertical = 16.dp))
                else AppRefreshContainer(Modifier.weight(1f), state.isLoading, model::refresh, enabled = !offline) {
                    holder.SaveableStateProvider("active-${state.section}-${state.region}-${state.selectedEngineerId}") {
                        CoordinationActiveContent(state, user?.displayName?.ifBlank { user.username } ?: "Текущий пользователь", width,
                            offline, model::selectRegion, model::openEngineer, { model.openRequest(it) }, copy, { mapOpen = true })
                    }
                }
            }
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
        if (comments != null) ClientPersonalCommentsHost(comments, Modifier.align(Alignment.BottomCenter))
    }
    terminal?.let { WarehouseRequestsDialog(it, simpleOneRepository, owner, offline) { terminal = null } }
}

@Composable
private fun CoordinationActiveContent(state: CoordinationUiState, userName: String, width: AppWidthClass, offline: Boolean,
    onRegion: (CoordinationRegion) -> Unit, onEngineer: (String) -> Unit, onRequest: (SimpleOneRequest) -> Unit, copy: (String) -> Unit, onMap: () -> Unit,
) {
    val group = state.currentGroup
    val requests = remember(group?.requests, state.selectedEngineerId) { if (state.selectedEngineerId != null) state.engineerRequests else group?.requests.orEmpty().sortedCoordinationRequests() }
    val engineers = remember(group?.requests) { coordinationEngineers(group?.requests.orEmpty()) }
    val detail = state.selectedEngineerId != null
    val returning = state.section == CoordinationSection.ReturnEquipment
    val header: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (detail && !ru.lumastack.lumawork.BuildConfig.LOCAL_ONLY) Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { CoordinationSummary(state, userName, engineers, true, onRegion) }
                MapButton(onMap)
            } else CoordinationSummary(state, userName, engineers, detail, onRegion)
            if (offline) Text("Сохранённые данные. Для обновления подключитесь к сети.", style = MaterialTheme.typography.bodySmall)
            listOfNotNull(state.errorMessage, state.statusErrorMessage).distinct().forEach { error ->
                Text(error, color = MaterialTheme.colorScheme.error)
            }
        }
    }
    if (group != null && requests.isEmpty()) {
        Column(Modifier.fillMaxSize().padding(horizontal = AppContentHorizontalPadding, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            header()
            if (detail) CoordinationMessage("Активных заявок нет", when {
                state.errorMessage != null -> "В последних сохранённых данных активных заявок нет."
                state.selectedEngineerId == CoordinationEngineer.UNASSIGNED_ID -> "Все активные заявки региона уже назначены инженерам."
                else -> "У инженера больше нет активных заявок в выбранном регионе."
            }) else ActiveRequestsEmptyState(Modifier.weight(1f).fillMaxWidth())
        }
        return
    }
    LazyVerticalGrid(GridCells.Fixed(if (width == AppWidthClass.Compact) 1 else 2), contentPadding = PaddingValues(horizontal = AppContentHorizontalPadding, vertical = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(if (detail) 10.dp else 12.dp), modifier = Modifier.fillMaxSize()) {
        item("summary", span = { GridItemSpan(maxLineSpan) }) {
            header()
        }
        when {
            state.isLoading && group == null -> item("loading", span = { GridItemSpan(maxLineSpan) }) { Row(Modifier.padding(20.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) { CircularProgressIndicator(Modifier.size(22.dp)); Text("Загружаю активные заявки") } }
            group == null -> item("no-cache", span = { GridItemSpan(maxLineSpan) }) { CoordinationMessage("Нет сохранённых данных", "Подключитесь к интернету и обновите координацию.") }
            !detail && !returning -> {
                item("engineers-title", span = { GridItemSpan(maxLineSpan) }) { Column { Text("Распределение", style = MaterialTheme.typography.titleMedium); Text("По инженерам и без назначения", style = MaterialTheme.typography.bodySmall) } }
                items(engineers, key = { it.id }) { engineer -> AppCard(onClick = { onEngineer(engineer.id) }) {
                    Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (engineer.isUnassigned) Icon(painterResource(R.drawable.ic_nav_groups), null, tint = MaterialTheme.colorScheme.primary)
                        else Icon(Icons.Default.Person, null, tint = MaterialTheme.colorScheme.primary)
                        Text(engineer.name, Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
                        Text(engineer.requestCount.toString(), color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null)
                    }
                } }
            }
            else -> {
                if (returning) item("return-title", span = { GridItemSpan(maxLineSpan) }) { Column { Text("Мои возвраты", style = MaterialTheme.typography.titleMedium); Text("Активные заявки текущего пользователя", style = MaterialTheme.typography.bodySmall) } }
                items(requests, key = { it.id }) { CoordinationRequestCard(it, it.id in state.loadingStatusIds, returning, { onRequest(it) }, copy) }
            }
        }
    }
}

@Composable
private fun CoordinationSummary(state: CoordinationUiState, userName: String, engineers: List<CoordinationEngineer>, detail: Boolean, onRegion: (CoordinationRegion) -> Unit) {
    if (detail) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.LocationOn, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary)
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(state.region.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                val count = state.engineerRequests.size
                Text("$count ${coordinationRequestCountTitle(count)}", style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        return
    }
    if (state.section == CoordinationSection.Distribution) {
        CoordinationRegionSummary(state, engineers, onRegion)
        return
    }
    AppCard(Modifier.fillMaxWidth()) { Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) { Text("Возврат ТО", style = MaterialTheme.typography.titleMedium); Text(userName, style = MaterialTheme.typography.bodyMedium) }
            if (state.isLoading) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
            Text("${state.currentGroup?.requests?.size ?: 0} заявок", style = MaterialTheme.typography.titleMedium)
        }
        state.currentGroup?.updatedAtEpochMillis?.let { CoordinationUpdatedAt(it) }
    } }
}

@Composable
private fun CoordinationRegionSummary(state: CoordinationUiState, engineers: List<CoordinationEngineer>, onRegion: (CoordinationRegion) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val engineerCount = engineers.count { !it.isUnassigned }
    val requestCount = state.currentGroup?.requests?.size ?: 0
    Column(Modifier.fillMaxWidth().padding(horizontal = 2.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top) {
            Box(Modifier.size(40.dp).background(colors.primary.copy(alpha = .12f), CircleShape), contentAlignment = Alignment.Center) {
                Icon(painterResource(R.drawable.ic_nav_groups), null, Modifier.size(24.dp), tint = colors.primary)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Регион / город", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = colors.onSurfaceVariant)
                Box {
                    TextButton(onClick = { menu = true }, contentPadding = PaddingValues(0.dp)) {
                        Text(state.region.title, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold, color = colors.onSurface, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Spacer(Modifier.width(8.dp))
                        Column {
                            Icon(Icons.Default.KeyboardArrowUp, null, Modifier.size(12.dp))
                            Icon(Icons.Default.KeyboardArrowDown, null, Modifier.size(12.dp))
                        }
                    }
                    DropdownMenu(menu, { menu = false }) {
                        CoordinationRegion.entries.forEach { region ->
                            DropdownMenuItem(text = { Text(region.title) }, onClick = { menu = false; onRegion(region) },
                                trailingIcon = { if (region == state.region) Icon(Icons.Default.Check, null) })
                        }
                    }
                }
                Text("Координация СО ТО Крым", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            }
            if (state.isLoading) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        }
        HorizontalDivider(color = colors.onSurface.copy(alpha = .12f))
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            CoordinationSummaryMetric(engineerCount, coordinationEngineerCountTitle(engineerCount), Modifier.weight(1f).fillMaxHeight())
            CoordinationSummaryMetric(requestCount, coordinationRequestCountTitle(requestCount), Modifier.weight(1f).fillMaxHeight())
        }
        state.currentGroup?.updatedAtEpochMillis?.let { CoordinationUpdatedAt(it) }
    }
}

@Composable
private fun CoordinationSummaryMetric(value: Int, title: String, modifier: Modifier = Modifier) {
    Surface(modifier, shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainerHighest) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 9.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(value.toString(), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Text(title, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun CoordinationUpdatedAt(updatedAtEpochMillis: Long) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val now by produceState(Instant.now(), updatedAtEpochMillis, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (isActive) {
                value = Instant.now()
                delay(60_000)
            }
        }
    }
    Text("Обновлено ${coordinationUpdatedText(updatedAtEpochMillis, now)}",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun CoordinationRequestCard(request: SimpleOneRequest, loading: Boolean, returning: Boolean, open: () -> Unit, copy: (String) -> Unit) {
    val data = remember(request, loading, returning) { CoordinationRequestPresentation(request, loading, usesMulticardStatus = !returning) }
    AppCard(onClick = open, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp)) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                SelectionContainer(Modifier.weight(1f, fill = false)) {
                    Text(data.primaryNumber, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                data.secondaryNumber?.let {
                    Text("| $it", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (data.typeTitle.isNotBlank()) Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(RequestTypeIcons.forType(data.typeTitle), null, Modifier.size(17.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(data.typeTitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                data.status?.let { status ->
                    val tint = coordinationStatusColor(status)
                    Row(Modifier.weight(1f, fill = false).background(tint.copy(alpha = .12f), CircleShape)
                        .padding(horizontal = 10.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        if (status == "Загружаю статус") CircularProgressIndicator(Modifier.size(12.dp), color = tint, strokeWidth = 1.5.dp)
                        else Box(Modifier.size(7.dp).background(tint, CircleShape))
                        Text(status, color = tint, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            HorizontalDivider()
            Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Column(Modifier.weight(1f)) { CoordinationCopyField("ID терминала", data.terminalText, data.terminal, copy) }
                VerticalDivider(Modifier.fillMaxHeight())
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    CoordinationCopyField("S/N установки", data.installedSerialText, data.installedSerial, copy)
                    CoordinationCopyField("S/N демонтажа", data.dismantledSerialText, data.dismantledSerial, copy)
                }
            }
            if (data.registeredAt != null || data.deadline != null) { HorizontalDivider(); Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                data.registeredAt?.let { Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.DateRange, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } }
                data.deadline?.let { Text("До $it", style = MaterialTheme.typography.bodySmall, color = if (request.isOverdue()) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant) }
            } }
            if (data.address.isNotBlank()) { HorizontalDivider(); Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
                Icon(Icons.Default.LocationOn, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("Адрес: ${data.address}", Modifier.requestAddressActions(data.address), style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            } }
        }
    }
}

@Composable
private fun CoordinationCopyField(title: String, display: String, value: String, copy: (String) -> Unit) {
    Row(Modifier.fillMaxWidth().then(if (value.isBlank()) Modifier else Modifier.clickable(onClickLabel = "Скопировать $title") { copy(value) })
        .padding(vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.Top) {
        if (title == "ID терминала") Text("#", Modifier.width(16.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        else Icon(painterResource(R.drawable.ic_barcode_scan), null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("$title: $display", style = MaterialTheme.typography.bodySmall, overflow = TextOverflow.Ellipsis)
    }
}
@Composable
internal fun CoordinationMessage(title: String, message: String, modifier: Modifier = Modifier) {
    AppCard(modifier.fillMaxWidth()) { Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium); Text(message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    } }
}
private val COORDINATION_UPDATED = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm", Locale.forLanguageTag("ru"))
private val COORDINATION_UPDATED_TIME = DateTimeFormatter.ofPattern("HH:mm", Locale.forLanguageTag("ru"))

internal fun coordinationUpdatedText(updatedAtEpochMillis: Long, now: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault()): String {
    val updated = Instant.ofEpochMilli(updatedAtEpochMillis).atZone(zone)
    val today = now.atZone(zone).toLocalDate()
    val day = when (updated.toLocalDate()) {
        today -> "сегодня"
        today.minusDays(1) -> "вчера"
        else -> return COORDINATION_UPDATED.format(updated)
    }
    return "$day, ${COORDINATION_UPDATED_TIME.format(updated)}"
}

internal fun coordinationEngineerCountTitle(count: Int): String = coordinationCountTitle(count, "инженер", "инженера", "инженеров")

internal fun coordinationRequestCountTitle(count: Int): String = coordinationCountTitle(count, "активная заявка", "активные заявки", "активных заявок")

private fun coordinationCountTitle(count: Int, one: String, few: String, many: String): String = when {
    count % 100 in 11..14 -> many
    count % 10 == 1 -> one
    count % 10 in 2..4 -> few
    else -> many
}

@Composable
private fun coordinationStatusColor(status: String): androidx.compose.ui.graphics.Color {
    val value = status.lowercase()
    return when {
        listOf("ожидан", "waiting", "pending").any(value::contains) -> androidx.compose.ui.graphics.Color(0xFFB26A00)
        listOf("отказ", "отмен", "cancel").any(value::contains) -> MaterialTheme.colorScheme.error
        listOf("решен", "выполн", "закрыт", "completed").any(value::contains) -> androidx.compose.ui.graphics.Color(0xFF25824F)
        value.contains("недоступ") -> MaterialTheme.colorScheme.onSurfaceVariant
        else -> MaterialTheme.colorScheme.primary
    }
}
