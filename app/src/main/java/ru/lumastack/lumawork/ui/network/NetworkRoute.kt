package ru.lumastack.lumawork.ui.network

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.launch
import ru.lumastack.lumawork.BuildConfig
import ru.lumastack.lumawork.R
import ru.lumastack.lumawork.data.network.CheckResult
import ru.lumastack.lumawork.data.network.EthernetInterface
import ru.lumastack.lumawork.data.network.EthernetStatus
import ru.lumastack.lumawork.data.network.NetworkSnapshot
import ru.lumastack.lumawork.data.network.NetworkTransport
import ru.lumastack.lumawork.data.network.ethernetDiagnostics
import ru.lumastack.lumawork.data.network.speedTestEndpoint
import ru.lumastack.lumawork.ui.adaptive.AppWidthClass
import ru.lumastack.lumawork.ui.shell.AppHeaderActions
import ru.lumastack.lumawork.ui.shell.AppHeaderBackHandler
import ru.lumastack.lumawork.ui.theme.AppCard
import ru.lumastack.lumawork.ui.theme.AppContentHorizontalPadding

private enum class NetworkTool(val title: String) {
    Ethernet("Ethernet-модем"),
    Connections("Диагностика подключений"),
    Speed("Замер скорости"),
}

@Composable
internal fun NetworkRoute(widthClass: AppWidthClass, sessionToken: String?) {
    val model: NetworkViewModel = viewModel()
    val context = LocalContext.current
    val settingsNotice = remember { SnackbarHostState() }
    val speedEndpoint = remember { speedTestEndpoint(BuildConfig.LUMAWORK_SPEED_TEST_URL) }
    val scope = rememberCoroutineScope()
    val openSettings: () -> Unit = {
        if (model.openSettings(context) == null) scope.launch {
            settingsNotice.showSnackbar("Откройте настройки Android и найдите «Ethernet-модем».")
        }
    }
    val ui by model.state.collectAsStateWithLifecycle()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var selected by rememberSaveable { mutableStateOf<NetworkTool?>(null) }
    val tool = selected
    val maxWidth = if (widthClass == AppWidthClass.Expanded) 820.dp else 680.dp
    LaunchedEffect(lifecycle, model) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { model.observe() }
    }
    AppHeaderBackHandler(enabled = tool != null) { selected = null }
    if (tool != null) {
        AppHeaderActions(title = { Text(tool.title, maxLines = 1, overflow = TextOverflow.Ellipsis) }, actions = {})
    }

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        val modifier = Modifier.widthIn(max = maxWidth).fillMaxSize()
        when (tool) {
            null -> NetworkTools(ui.snapshot, modifier, openSettings) { selected = it }
            NetworkTool.Ethernet -> EthernetScreen(ui, model, modifier, openSettings)
            NetworkTool.Connections -> NetworkConnectionsScreen(ui.snapshot, modifier)
            NetworkTool.Speed -> NetworkSpeedScreen(ui.snapshot, speedEndpoint, sessionToken, model, modifier)
        }
        SnackbarHost(settingsNotice, Modifier.align(Alignment.BottomCenter))
    }
}

@Composable
private fun NetworkTools(
    snapshot: NetworkSnapshot,
    modifier: Modifier,
    onOpenSettings: () -> Unit,
    onSelect: (NetworkTool) -> Unit,
) {
    val clients = snapshot.ethernetClients
    Column(
        modifier.verticalScroll(rememberScrollState()).padding(networkPadding),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (clients.isNotEmpty() || snapshot.awaitingEthernetClient) {
            EthernetClientCard(clients)
        }
        NetworkCard {
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(painterResource(R.drawable.ic_network_ethernet), null, Modifier.size(24.dp),
                    tint = MaterialTheme.colorScheme.primary)
                Text("Ethernet-модем", style = MaterialTheme.typography.titleMedium)
            }
            EthernetSummary(snapshot)
            TetheringButton(snapshot, onOpenSettings)
            SecondaryText("В настройках Android включите «Ethernet-модем».")
            TextButton(onClick = { onSelect(NetworkTool.Ethernet) }, modifier = Modifier.fillMaxWidth()) {
                Text("Диагностика и подробности")
            }
        }
        NetworkCard {
            TextButton(onClick = { onSelect(NetworkTool.Connections) }) {
                ActionContent(Icons.Default.Info, NetworkTool.Connections.title)
            }
            TextButton(onClick = { onSelect(NetworkTool.Speed) }) {
                ActionContent(Icons.Default.PlayArrow, NetworkTool.Speed.title)
            }
        }
    }
}

@Composable
private fun EthernetClientCard(clients: List<EthernetInterface>) {
    NetworkCard {
        Text("Подключение по Ethernet", style = MaterialTheme.typography.titleMedium)
        if (clients.isEmpty()) {
            SecondaryText("Ожидание подключения. IP не получен.")
            NetworkField("MAC", "Android не показывает")
        }
        clients.forEachIndexed { index, link ->
            if (index > 0) HorizontalDivider()
            val properties = link.clientProperties
            val addresses = properties?.addresses.orEmpty()
            if (addresses.isEmpty()) {
                SecondaryText("IP не получен.")
            } else {
                addresses.groupBy { it.ipv4 }.entries.sortedByDescending { it.key }.forEach { (ipv4, ips) ->
                    NetworkField(
                        if (ipv4) "IPv4" else "IPv6",
                        ips.joinToString("\n") { "${it.address}/${it.prefixLength}" },
                    )
                }
                if (addresses.all { it.linkLocal }) SecondaryText("Получен только локальный IP.")
            }
            NetworkField("MAC", link.macAddress ?: "Android не показывает")
            NetworkField("Шлюз", properties?.gateways.orEmpty().joinToString("\n").ifEmpty { "Нет данных" })
            NetworkField("DNS", properties?.dnsServers.orEmpty().joinToString("\n").ifEmpty { "Нет данных" })
            properties?.dhcpServer?.let { NetworkField("DHCP-сервер", it) }
            NetworkField("Интерфейс", link.name)
        }
    }
}

@Composable
internal fun NetworkField(label: String, value: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            label, Modifier.weight(0.28f), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(value, Modifier.weight(0.72f), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun EthernetSummary(snapshot: NetworkSnapshot) {
    val status = snapshot.ethernetStatus
    val title = if (snapshot.device == null) "Проверяем подключение" else status.label()
    NetworkStatusLine(title, status == EthernetStatus.Active, snapshot.device == null)
    InfoLine("Интернет на телефоне", listOfNotNull(snapshot.transport?.label(), snapshot.internet.label()).joinToString(" · "))
    InfoLine("Источник раздачи", "Android не сообщил, какую сеть выбрал для раздачи.")
    InfoLine("Кабель", snapshot.cableLabel())
    if (snapshot.transport == NetworkTransport.Wifi) {
        SecondaryText("Если нужна раздача мобильных данных, отключите Wi-Fi на телефоне.")
    }
    if (snapshot.transport == NetworkTransport.Vpn) {
        SecondaryText("Подключённое оборудование может выходить в интернет вне VPN телефона.")
    }
}

@Composable
private fun TetheringButton(snapshot: NetworkSnapshot, onOpenSettings: () -> Unit) {
    Button(onClick = onOpenSettings, modifier = Modifier.fillMaxWidth()) {
        ActionContent(Icons.Default.Settings, snapshot.tetheringActionLabel())
    }
}

@Composable
private fun EthernetScreen(ui: NetworkUiState, model: NetworkViewModel, modifier: Modifier, onOpenSettings: () -> Unit) {
    val snapshot = ui.snapshot
    val context = LocalContext.current
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    var detailsOpen by rememberSaveable { mutableStateOf(false) }
    var diagnosticsOpen by rememberSaveable { mutableStateOf(false) }
    var checked by rememberSaveable { mutableStateOf(false) }

    Box(modifier) {
        LazyColumn(
            Modifier.fillMaxSize(),
            state = listState,
            contentPadding = networkPadding,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item("status") {
                NetworkCard {
                    EthernetSummary(snapshot)
                    SecondaryText(snapshot.statusExplanation())
                    HorizontalDivider(Modifier.padding(vertical = 2.dp))
                    InfoLine("Адаптер", snapshot.adapterLabel())
                    InfoLine("Интернет на подключённом устройстве", "Не проверен")
                }
            }
            item("actions") {
                NetworkCard {
                    TetheringButton(snapshot, onOpenSettings)
                    SecondaryText(snapshot.settingsPath())
                    SecondaryText("Для проверки мобильной раздачи оставьте мобильные данные на телефоне и отключите его Wi-Fi. На втором устройстве отключите Wi-Fi и мобильную сеть, если она есть, затем откройте сайт по кабелю.")
                    OutlinedButton(
                        onClick = {
                            checked = true
                            diagnosticsOpen = true
                            model.checkConnection()
                            scope.launch { listState.animateScrollToItem(2) }
                        },
                        enabled = !ui.checking,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        if (ui.checking) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                            Text("Проверяем подключение", modifier = Modifier.padding(start = 8.dp))
                        } else {
                            ActionContent(Icons.Default.Refresh, "Проверить подключение")
                        }
                    }
                }
            }
            if (checked) {
                item("diagnostics") {
                    ExpandableNetworkCard("Результаты диагностики", diagnosticsOpen, { diagnosticsOpen = !diagnosticsOpen }) {
                        val checks = snapshot.ethernetDiagnostics()
                        checks.forEachIndexed { index, check ->
                            if (index > 0) HorizontalDivider()
                            val (icon, label) = when (check.result) {
                                CheckResult.Passed -> Icons.Default.CheckCircle to "Подтверждено"
                                CheckResult.Failed -> Icons.Default.Warning to "Требуется внимание"
                                CheckResult.Unknown -> Icons.Default.Info to "Не удалось проверить"
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Icon(icon, label, Modifier.padding(top = 2.dp).size(18.dp), tint = statusColor(check.result))
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Text(check.title, style = MaterialTheme.typography.titleSmall)
                                    SecondaryText(check.explanation)
                                }
                            }
                        }
                    }
                }
            }
            item("details") {
                ExpandableNetworkCard("Подробная информация", detailsOpen, { detailsOpen = !detailsOpen }) {
                    snapshot.detailGroups(context).forEachIndexed { index, group ->
                        if (index > 0) HorizontalDivider()
                        Text(group.title, style = MaterialTheme.typography.titleSmall)
                        group.fields.forEach { (label, value) -> InfoLine(label, value) }
                    }
                }
                TextButton(
                    enabled = snapshot.device != null,
                    onClick = {
                        val message = if (copyNetworkInfo(context, snapshot)) "Сетевая информация скопирована" else "Не удалось скопировать информацию"
                        scope.launch { snackbar.showSnackbar(message) }
                    },
                    modifier = Modifier.padding(top = 4.dp).fillMaxWidth(),
                ) { Text("Скопировать сетевую информацию") }
            }
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
    }
}

@Composable
private fun ExpandableNetworkCard(
    title: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    AppCard(modifier = Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onToggle)
                .semantics { stateDescription = if (expanded) "Развёрнуто" else "Свёрнуто" }
                .padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            Icon(if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown, null)
        }
        AnimatedVisibility(expanded) {
            Column(
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                content = content,
            )
        }
    }
}

@Composable
internal fun NetworkCard(content: @Composable ColumnScope.() -> Unit) {
    AppCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}

@Composable
private fun NetworkStatusLine(label: String, positive: Boolean, loading: Boolean) {
    Row(
        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (loading) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        else Icon(if (positive) Icons.Default.CheckCircle else Icons.Default.Info, null, Modifier.size(20.dp),
            tint = statusColor(if (positive) CheckResult.Passed else CheckResult.Unknown))
        AnimatedContent(targetState = label, label = "network status") { title ->
            Text(title, style = MaterialTheme.typography.titleMedium)
        }
    }
}

@Composable
private fun ActionContent(icon: ImageVector, label: String) {
    Icon(icon, null, Modifier.size(18.dp))
    Text(label, modifier = Modifier.padding(start = 8.dp))
}

@Composable
private fun InfoLine(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun SecondaryText(value: String) {
    Text(value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun statusColor(status: CheckResult) = when (status) {
    CheckResult.Passed -> MaterialTheme.colorScheme.primary
    CheckResult.Failed -> MaterialTheme.colorScheme.error
    CheckResult.Unknown -> MaterialTheme.colorScheme.onSurfaceVariant
}

internal val networkPadding = PaddingValues(
    start = AppContentHorizontalPadding, end = AppContentHorizontalPadding, top = 16.dp, bottom = 28.dp,
)
