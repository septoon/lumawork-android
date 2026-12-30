package ru.lumastack.lumawork.ui.requests

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.os.CancellationSignal
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PageSize
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.*
import ru.lumastack.lumawork.domain.simpleone.SimpleOneRequest
import ru.lumastack.lumawork.ui.shell.LocalOverlayPadding
import ru.lumastack.lumawork.ui.shell.AppHeaderActions
import ru.lumastack.lumawork.ui.shell.AppHeaderBackHandler
import java.time.LocalDateTime

@Composable
internal fun RequestsMapScreen(
    requests: List<SimpleOneRequest>, owner: String, warehouseAddress: String?, visible: Boolean,
    close: () -> Unit, card: @Composable (SimpleOneRequest) -> Unit,
) {
    val context = LocalContext.current
    val controller = remember { RequestMapController() }
    val geocoder = remember(owner) { RequestGeocoder(context, owner) }
    var revision by remember { mutableIntStateOf(0) }
    var rows by remember { mutableStateOf(emptyList<MapRequest>()) }
    val byId = remember(requests) { requests.associateBy { it.id } }
    var hidden by remember { mutableStateOf(emptySet<String>()) }
    var showWarehouse by remember { mutableStateOf(true) }
    var selection by remember { mutableStateOf(emptyList<String>()) }
    var editing by remember { mutableStateOf<MapRequest?>(null) }
    var missingOpen by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    val warehouse = warehouseAddress?.trim()?.takeIf { it.isNotBlank() }
    LaunchedEffect(geocoder, requests, warehouse, revision) {
        rows = withContext(Dispatchers.IO) { geocoder.resolve(requests, warehouse) }
        if (editing !in rows) editing = null
    }
    val depot = remember(rows, warehouse) { rows.find { it.id == WAREHOUSE_ID && it.address == warehouse } }
    val available = remember(rows, byId) { rows.filter { it.id in byId } }
    val types = remember(available) { available.map { it.type }.distinct().sorted() }
    val filtered = remember(available, hidden) { available.filter { it.type !in hidden } }
    val missing = remember(filtered) { filtered.filter { it.point == null } }
    val selected = remember(filtered, selection) {
        val ids = selection.toSet()
        filtered.filter { it.id in ids && it.point != null }
    }
    val now by produceState(LocalDateTime.now(), visible) {
        while (visible) { value = LocalDateTime.now(); delay(60_000) }
    }
    val pins = remember(filtered, now) {
        filtered.mapNotNull { row -> row.point?.let {
            RequestPin(row.id, it, PinIcon(row.type, row.urgent, row.deadline?.isBefore(now) == true))
        } }
    }

    fun clear() { selection = emptyList(); controller.highlight(null); missingOpen = false }
    fun edit(item: MapRequest) {
        clear()
        editing = item
        item.point?.let { controller.center(it) }
    }
    fun confirm(item: MapRequest, point: RequestPoint?) {
        geocoder.save(item, point)
        if (item.id == WAREHOUSE_ID) showWarehouse = true
        editing = null
        revision++
    }
    if (visible) {
        AppHeaderBackHandler { if (editing != null) editing = null else if (missingOpen) clear() else close() }
        AppHeaderActions(overlay = true, title = {
            Text("Заявки на карте", style = MaterialTheme.typography.titleMedium, maxLines = 1,
                modifier = Modifier.background(MaterialTheme.colorScheme.surface.copy(alpha = .9f), RoundedCornerShape(24.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp))
        }) {
            var menu by remember { mutableStateOf(false) }
            Box {
                FilledTonalIconButton({ menu = true }, enabled = editing == null) { Icon(Icons.Default.Settings, "Фильтры") }
                DropdownMenu(menu, { menu = false }) {
                    if (selected.isNotEmpty()) {
                        DropdownMenuItem({ Text("Уточнить метку заявки") }, {
                            menu = false
                            selected.firstOrNull { it.id == controller.selected }?.let(::edit)
                        })
                    }
                    depot?.let {
                        DropdownMenuItem({ Text("Показывать склад") }, { showWarehouse = !showWarehouse; clear() },
                            trailingIcon = { Checkbox(showWarehouse, null) })
                        DropdownMenuItem({ Text("Указать склад на карте") }, { menu = false; edit(it) })
                        HorizontalDivider()
                    }
                    DropdownMenuItem({ Text("Все типы") }, { hidden = emptySet(); clear() })
                    types.forEach { type ->
                        DropdownMenuItem({ Text(type.ifBlank { "Тип не указан" }) }, {
                            hidden = if (type in hidden) hidden - type else hidden + type
                            clear()
                        }, trailingIcon = { Checkbox(type !in hidden, null) })
                    }
                }
            }
        }
    }
    val offline = mapOffline()
    val locate = rememberLocationAction(visible, { controller.center(it, true) }, { notice = it })
    Box(Modifier.fillMaxSize()) {
        RequestMapView(controller, pins, depot?.point.takeIf { showWarehouse }) { ids ->
            if (visible && editing == null) {
                clear()
                selection = ids
                if (WAREHOUSE_ID in ids) controller.highlight(WAREHOUSE_ID)
            }
        }
        if (editing != null) Text("+", Modifier.align(Alignment.Center).background(MaterialTheme.colorScheme.surface,
            RoundedCornerShape(6.dp)).padding(horizontal = 6.dp), fontSize = 30.sp)
        BoxWithConstraints(Modifier.fillMaxSize().padding(LocalOverlayPadding.current)) {
            val panelHeight = minOf(440.dp, maxHeight * .55f)
            val viewportWidth = maxWidth
            Column(Modifier.align(Alignment.TopCenter).padding(10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                if (offline || controller.failed) {
                    FilledTonalButton(onClick = controller::reload) { Text("Карта недоступна. Проверить сеть и повторить") }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                    if (editing == null && (missing.isNotEmpty() || showWarehouse && depot != null && depot.point == null)) {
                        FilledTonalButton({
                            if (missing.isEmpty() && depot != null) edit(depot)
                            else if (missingOpen) clear()
                            else { clear(); missingOpen = true }
                        }) { Text(if (missing.isEmpty()) "Указать склад" else "Без координат · ${missing.size}") }
                    }
                    Spacer(Modifier.weight(1f))
                    Column {
                        FilledTonalIconButton(locate) { Icon(Icons.Default.LocationOn, "Моё местоположение") }
                        FilledTonalIconButton({ clear(); controller.fit() }) { Icon(androidx.compose.ui.res.painterResource(ru.lumastack.lumawork.R.drawable.ic_requests_map), "Все заявки") }
                    }
                }
            }
            Column(Modifier.align(Alignment.BottomCenter), horizontalAlignment = Alignment.CenterHorizontally) {
                val item = editing
                if (item != null) {
                    Surface(shape = RoundedCornerShape(18.dp), modifier = Modifier.padding(8.dp)) {
                        Column(Modifier.padding(12.dp)) {
                            Text(item.address.ifBlank { item.id }, fontWeight = FontWeight.SemiBold, maxLines = 3)
                            Text("Приблизьте карту и наведите прицел на здание", style = MaterialTheme.typography.bodySmall)
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                TextButton({ editing = null }) { Text("Отмена") }
                                if (item.manual) TextButton({ confirm(item, null) }) { Text("Снять") }
                                Button({
                                    val point = controller.confirmedCenter()
                                    if (point == null) notice = "Приблизьте карту до уровня здания." else confirm(item, point)
                                }) { Text("Сохранить") }
                            }
                        }
                    }
                }
                val showDepot = WAREHOUSE_ID in selection && depot?.point != null && showWarehouse
                val cards = if (missingOpen) missing else selected
                AnimatedContent(
                    targetState = if (showDepot) listOfNotNull(depot) else cards,
                    transitionSpec = {
                        (slideInVertically { it } + fadeIn()) togetherWith (slideOutVertically { it } + fadeOut())
                    },
                    contentAlignment = Alignment.BottomCenter,
                    label = "Request cards",
                ) { pages ->
                    if (pages.firstOrNull()?.id == WAREHOUSE_ID) {
                        val row = pages.first()
                        Surface(Modifier.padding(horizontal = 12.dp), shape = RoundedCornerShape(18.dp)) {
                            Column(Modifier.fillMaxWidth().padding(16.dp).dismissDown(::clear)) {
                                Text("Склад", style = MaterialTheme.typography.titleMedium)
                                Text(row.address)
                                TextButton({ edit(row) }) { Text("Уточнить") }
                            }
                        }
                    } else if (pages.isNotEmpty()) {
                        val width = minOf(480.dp, viewportWidth - if (pages.size > 1) 56.dp else 24.dp)
                        val pager = rememberPagerState { pages.size }
                        if (pages == cards && pages.first().point != null) {
                            LaunchedEffect(pager, pages) {
                                snapshotFlow { pager.settledPage }.collect { controller.highlight(pages.getOrNull(it)?.id) }
                            }
                        }
                        HorizontalPager(pager, Modifier.heightIn(max = panelHeight).fillMaxWidth(),
                            pageSize = PageSize.Fixed(width), pageSpacing = 10.dp,
                            contentPadding = PaddingValues(start = 12.dp, end = viewportWidth - width - 12.dp),
                            key = { pages[it].id }, verticalAlignment = Alignment.Bottom) { index ->
                            val row = pages[index]
                            Column(Modifier.fillMaxWidth().nestedScroll(rememberCardDismiss(::clear)).verticalScroll(rememberScrollState()),
                                horizontalAlignment = Alignment.CenterHorizontally) {
                                byId[row.id]?.let { CompositionLocalProvider(LocalRequestAddressMaps provides false) { card(it) } }
                                if (row.point == null) FilledTonalButton({ edit(row) }) { Text("Указать на карте") }
                            }
                        }
                    }
                }
                MapCredits()
            }
        }
    }
    notice?.let { message ->
        AlertDialog(onDismissRequest = { notice = null }, confirmButton = { TextButton({ notice = null }) { Text("Закрыть") } },
            text = { Text(message) })
    }
}

@Composable
private fun rememberCardDismiss(close: () -> Unit): NestedScrollConnection {
    val threshold = with(LocalDensity.current) { 56.dp.toPx() }
    val onClose by rememberUpdatedState(close)
    return remember(threshold) {
        object : NestedScrollConnection {
            var dragged = 0f
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput) {
                    dragged = if (available.y > 0) dragged + available.y else 0f
                    if (dragged >= threshold) { dragged = 0f; onClose() }
                }
                return Offset.Zero
            }
            override suspend fun onPreFling(available: androidx.compose.ui.unit.Velocity): androidx.compose.ui.unit.Velocity {
                dragged = 0f
                return androidx.compose.ui.unit.Velocity.Zero
            }
        }
    }
}

private fun Modifier.dismissDown(close: () -> Unit) = pointerInput(Unit) {
    var distance = 0f
    detectVerticalDragGestures(onDragStart = { distance = 0f },
        onDragEnd = { if (distance > 48.dp.toPx()) close() }) { _, dy -> distance += dy }
}

@Composable
private fun MapCredits() {
    val uri = androidx.compose.ui.platform.LocalUriHandler.current
    Surface(shape = RoundedCornerShape(10.dp)) {
        FlowRow(Modifier.padding(4.dp), horizontalArrangement = Arrangement.Center) {
            listOf("OpenFreeMap" to "https://openfreemap.org/", " © OpenMapTiles" to "https://openmaptiles.org/",
                " © OpenStreetMap" to "https://www.openstreetmap.org/copyright",
                " · ODbL" to "https://opendatacommons.org/licenses/odbl/1-0/").forEach { (title, link) ->
                Text(title, Modifier.clickable { uri.openUri(link) }, fontSize = 10.sp, color = MaterialTheme.colorScheme.primary)
            }
        }
    }
}

@Composable
private fun mapOffline(): Boolean {
    val network = LocalContext.current.getSystemService(ConnectivityManager::class.java)
    var offline by remember { mutableStateOf(network?.activeNetwork == null) }
    DisposableEffect(network) {
        val listener = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { offline = false }
            override fun onLost(network: Network) { offline = true }
        }
        network?.registerDefaultNetworkCallback(listener)
        onDispose { network?.unregisterNetworkCallback(listener) }
    }
    return offline
}

@Composable
private fun rememberLocationAction(visible: Boolean, show: (RequestPoint) -> Unit, error: (String) -> Unit): () -> Unit {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var signal by remember { mutableStateOf<CancellationSignal?>(null) }
    DisposableEffect(lifecycle, visible) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) signal?.cancel() }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); signal?.cancel() }
    }
    val coarse = Manifest.permission.ACCESS_COARSE_LOCATION
    val fine = Manifest.permission.ACCESS_FINE_LOCATION
    fun granted(permission: String) = ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    fun locate() {
        if (!visible || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        val manager = context.getSystemService(LocationManager::class.java)
        val provider = manager?.getProviders(true)?.firstOrNull { it == LocationManager.NETWORK_PROVIDER ||
            (it == LocationManager.GPS_PROVIDER && granted(fine)) }
        if (manager == null || provider == null) { error("Включите геолокацию в настройках."); return }
        signal?.cancel()
        val token = CancellationSignal()
        signal = token
        try {
            LocationManagerCompat.getCurrentLocation(manager, provider, token, ContextCompat.getMainExecutor(context)) {
                if (!token.isCanceled) {
                    if (it == null) error("Не удалось определить местоположение.") else show(RequestPoint(it.latitude, it.longitude))
                }
            }
        } catch (_: SecurityException) { error("Нет разрешения на геолокацию.") }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (granted(coarse)) locate() else error("Разрешите доступ к местоположению в настройках.")
    }
    return { if (granted(coarse)) locate() else permission.launch(arrayOf(coarse, fine)) }
}

@Composable
internal fun MapButton(open: () -> Unit) {
    FilledTonalButton(open, contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)) {
        Icon(androidx.compose.ui.res.painterResource(ru.lumastack.lumawork.R.drawable.ic_requests_map),
            null, Modifier.size(18.dp))
        Spacer(Modifier.width(6.dp))
        Text("Карты")
    }
}
