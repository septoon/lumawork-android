package ru.lumastack.lumawork.ui.network

import android.animation.ValueAnimator
import android.text.format.DateUtils
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.NumberFormat
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln1p
import kotlin.math.sin
import kotlinx.coroutines.delay
import okhttp3.HttpUrl
import ru.lumastack.lumawork.R
import ru.lumastack.lumawork.data.network.InternetState
import ru.lumastack.lumawork.data.network.MobileDataDetails
import ru.lumastack.lumawork.data.network.NetworkConnection
import ru.lumastack.lumawork.data.network.NetworkSnapshot
import ru.lumastack.lumawork.data.network.NetworkTransport
import ru.lumastack.lumawork.data.network.SpeedFailure
import ru.lumastack.lumawork.data.network.SpeedPhase

private enum class NetworkTile(val transport: NetworkTransport, val title: String, val icon: Int) {
    Mobile(NetworkTransport.Cellular, "Мобильная", R.drawable.ic_network_mobile),
    Wifi(NetworkTransport.Wifi, "Wi‑Fi", R.drawable.ic_network_wifi),
    Ethernet(NetworkTransport.Ethernet, "Ethernet", R.drawable.ic_network_topology),
}

@Composable
internal fun NetworkConnectionsScreen(
    snapshot: NetworkSnapshot,
    endpoint: HttpUrl?,
    token: String?,
    model: NetworkViewModel,
    scroll: ScrollState,
    selectedTransport: NetworkTransport,
    onSelectTransport: (NetworkTransport) -> Unit,
    modifier: Modifier,
) {
    Column(
        modifier.verticalScroll(scroll).padding(networkPadding),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val shape = RoundedCornerShape(14.dp)
            NetworkTile.entries.forEach { tile ->
                val selected = selectedTransport == tile.transport
                val colors = MaterialTheme.colorScheme
                val ink = if (selected) colors.primary else colors.onSurfaceVariant
                Surface(
                    modifier = Modifier.weight(1f).clip(shape).selectable(selected, role = Role.Tab) {
                        onSelectTransport(tile.transport)
                    },
                    shape = shape,
                    color = if (selected) colors.primary.copy(alpha = .12f) else colors.surfaceVariant.copy(alpha = .5f),
                    border = BorderStroke(1.dp, if (selected) colors.primary else colors.outlineVariant),
                    contentColor = ink,
                ) {
                    Column(
                        Modifier.heightIn(min = 70.dp).padding(horizontal = 4.dp, vertical = 10.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterVertically),
                    ) {
                        Icon(painterResource(tile.icon), contentDescription = null, modifier = Modifier.size(24.dp))
                        Text(tile.title, style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center)
                    }
                }
            }
        }
        NetworkSpeedCard(snapshot, endpoint, token, model)
        val now = rememberConnectionTime()
        NetworkConnectionDiagnostics(snapshot, selectedTransport, endpoint, token, model, now)
        NetworkConnectionDetails(snapshot, selectedTransport, now)
    }
}

@Composable
private fun NetworkConnectionDetails(snapshot: NetworkSnapshot, transport: NetworkTransport, now: Long) {
    val links = snapshot.connectionsForDisplay(transport)
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)) {
        val labelMaxWidth = maxWidth * .5f
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                "Информация о подключении",
                Modifier.semantics { heading() },
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            if (transport == NetworkTransport.Cellular) {
                snapshot.mobileData?.let { MobileConnectionFields(it, now, labelMaxWidth) }
            }
            if (links.isEmpty()) {
                val empty = when {
                    snapshot.device == null -> "Получаем данные о подключении…"
                    transport == NetworkTransport.Ethernet && snapshot.awaitingEthernetClient -> "Ожидаем подключения адаптера и получения IP-адреса."
                    else -> "Android не показывает подключение."
                }
                Text(empty, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            }
            links.forEachIndexed { index, link ->
                if (index > 0) HorizontalDivider()
                val active = snapshot.activeRoute?.let {
                    it.transport == transport && it.interfaceName != null && it.interfaceName == link.interfaceName
                } == true
                val usbAdapter = snapshot.usbAdapters.orEmpty().singleOrNull { link.interfaceName in it.interfaceNames }
                key(transport, link.interfaceName, index) {
                    ConnectionInfo(link, active, usbAdapter?.let { it.name ?: "USB-адаптер Ethernet" }, now, labelMaxWidth)
                }
            }
        }
    }
}

@Composable
private fun MobileConnectionFields(data: MobileDataDetails, now: Long, labelMaxWidth: Dp) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        data.operator?.let { ConnectionField("Оператор", it, labelMaxWidth) }
        data.networkType?.let { ConnectionField("Тип сети", it, labelMaxWidth) }
        data.roaming?.let { ConnectionField("Роуминг", if (it) "Да" else "Нет", labelMaxWidth) }
        data.signal?.takeIf { now < it.expiresAtMillis }?.let { signal ->
            signal.powerDbm?.let { ConnectionField("Мощность сигнала", "$it дБм", labelMaxWidth) }
            signal.qualityDb?.let { ConnectionField("Качество сигнала", "$it дБ", labelMaxWidth) }
            signal.signalToNoiseDb?.let { ConnectionField("Сигнал к помехам и шуму", "$it дБ", labelMaxWidth) }
        }
    }
}

@Composable
private fun ConnectionInfo(link: NetworkConnection, active: Boolean, adapter: String?, now: Long, labelMaxWidth: Dp) {
    val colors = MaterialTheme.colorScheme
    val wired = link.transport == NetworkTransport.Ethernet
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (active) {
                Text("Активное подключение", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
            link.wifi?.summaryFields()?.forEach { (label, value) -> ConnectionField(label, value, labelMaxWidth) }
            if (wired) {
                ConnectionField("Тип подключения", "Проводное", labelMaxWidth)
                adapter?.let { ConnectionField("Адаптер", it, labelMaxWidth) }
                if (link.properties.addresses.isEmpty() && link.internet == InternetState.Unknown) {
                    Text("Ожидаем IP-адрес.", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                }
            }
            link.properties.localAddressFields(useRouterLabels = wired || link.transport == NetworkTransport.Wifi)
                .forEach { (label, value) -> ConnectionField(label, value, labelMaxWidth) }
            if (wired) {
                link.properties.ipv4MaskField()?.let { (label, value) -> ConnectionField(label, value, labelMaxWidth) }
            }
            if (link.properties.dhcpServer != null && link.properties.addresses.any { it.ipv4 }) {
                ConnectionField("Получение IPv4", "Автоматическое (DHCP)", labelMaxWidth)
            }
            if (wired) link.observedSinceMillis?.let { start ->
                val elapsed = DateUtils.formatElapsedTime((now - start).coerceAtLeast(0) / 1_000)
                ConnectionField("Время подключения\nС момента обнаружения", elapsed, labelMaxWidth)
            }
        }

        link.assessment()?.let { assessment ->
            HorizontalDivider(color = colors.outlineVariant)
            val (icon, tint) = when (assessment.tone) {
                AssessmentTone.Positive -> Icons.Outlined.CheckCircle to colors.primary
                AssessmentTone.Attention -> Icons.Outlined.Warning to colors.error
                AssessmentTone.Neutral -> Icons.Outlined.Info to colors.onSurfaceVariant
            }
            Row(horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp), tint = tint)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(assessment.title, style = MaterialTheme.typography.titleSmall)
                    assessment.description?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    }
                }
            }
        }

        val details = link.detailFields()
        if (details.isNotEmpty()) ConnectionAdditionalInfo(details, labelMaxWidth)
    }
}

@Composable
private fun ConnectionAdditionalInfo(details: List<Pair<String, String>>, labelMaxWidth: Dp) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Column {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .clickable(role = Role.Button) { expanded = !expanded }
                .semantics { stateDescription = if (expanded) "Развёрнуто" else "Свёрнуто" }
                .padding(vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(painterResource(R.drawable.ic_network_details), null, Modifier.size(18.dp), tint = muted)
            Text("Дополнительная информация", Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium, color = muted)
            Icon(if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                null, Modifier.size(20.dp), tint = muted)
        }
        AnimatedVisibility(expanded) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                details.forEach { (label, value) -> ConnectionField(label, value, labelMaxWidth) }
            }
        }
    }
}

@Composable
private fun ConnectionField(label: String, value: String, labelMaxWidth: Dp) {
    val style = MaterialTheme.typography.bodyMedium
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(label, Modifier.widthIn(max = labelMaxWidth).alignByBaseline(), style = style, color = colors.onSurfaceVariant)
        Text(value, Modifier.weight(1f).alignByBaseline(), style = style, color = colors.onSurface,
            fontWeight = FontWeight.Medium, textAlign = TextAlign.End)
    }
}

@Composable
private fun NetworkSpeedCard(
    snapshot: NetworkSnapshot,
    endpoint: HttpUrl?,
    token: String?,
    model: NetworkViewModel,
) {
    val state by model.speed.collectAsStateWithLifecycle()
    val phase = state.phase
    val route = snapshot.activeRoute
    NetworkCard {
        Text("Скорость интернета", style = MaterialTheme.typography.titleMedium)
        NetworkField("Задержка HTTPS", state.latencyMs?.let { "${formatSpeed(it)} мс" } ?: "—")
        NetworkField("Скачивание", state.downloadMbps?.let { "${formatSpeed(it)} Мбит/с" } ?: "—")
        NetworkField("Отдача", state.uploadMbps?.let { "${formatSpeed(it)} Мбит/с" } ?: "—")
        NetworkField("Маршрут замера", (state.transport ?: route?.transport)?.label() ?: "Не определён")

        Column(Modifier.fillMaxWidth().padding(vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            if (phase == null) {
                val reason = when {
                    endpoint == null -> "Замер пока недоступен."
                    token.isNullOrBlank() -> "Войдите в LumaWork для замера."
                    snapshot.device == null -> "Получаем данные о подключении…"
                    route == null -> "Подключитесь к интернету для замера."
                    else -> null
                }
                MeasureSpeedButton(reason == null, onClick = {
                    if (route != null && endpoint != null && !token.isNullOrBlank()) model.startSpeed(endpoint, token, route)
                })
                Text(reason ?: "Один замер — около 12 МБ трафика.", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
            } else {
                SpeedGauge(state.liveMbps)
                Text(phase.title(), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.titleSmall, textAlign = TextAlign.Center)
                OutlinedButton(onClick = model::cancelSpeed, modifier = Modifier.padding(top = 8.dp)) {
                    Text("Отменить")
                }
            }
        }
        state.failure?.let { Text(it.message(), color = MaterialTheme.colorScheme.error) }
        if (state.cancelled) Text("Замер отменён.", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun MeasureSpeedButton(enabled: Boolean, onClick: () -> Unit) {
    val animate = enabled && networkAnimationsEnabled()
    val pulse = remember { Animatable(0f) }
    val accent = MaterialTheme.colorScheme.primary
    val diameter = 122.dp * LocalDensity.current.fontScale.coerceIn(1f, 1.6f)
    LaunchedEffect(animate) {
        pulse.snapTo(0f)
        if (animate) {
            delay(2_500)
            while (true) {
                pulse.animateTo(1f, tween(1_650))
                pulse.snapTo(0f)
                delay(5_500)
            }
        }
    }
    Box(Modifier.size(diameter + 40.dp), contentAlignment = Alignment.Center) {
        if (animate) {
            Canvas(Modifier.matchParentSize()) {
                val buttonRadius = diameter.toPx() / 2f
                val progress = pulse.value
                val opacity = sin(PI * progress).toFloat().coerceAtLeast(0f)
                drawCircle(accent.copy(alpha = opacity * .34f),
                    radius = buttonRadius + 3.dp.toPx() + 15.dp.toPx() * progress,
                    style = Stroke(width = 1.dp.toPx()))
            }
        }
        Button(
            onClick = onClick,
            enabled = enabled,
            shape = CircleShape,
            contentPadding = PaddingValues(8.dp),
            modifier = Modifier.size(diameter).graphicsLayer {
                val scale = if (animate) 1f + .022f * sin(PI * pulse.value).toFloat() else 1f
                scaleX = scale
                scaleY = scale
            },
        ) {
            Text("Измерить\nскорость", textAlign = TextAlign.Center, style = MaterialTheme.typography.titleSmall)
        }
    }
}

private fun networkAnimationsEnabled(): Boolean = ValueAnimator.areAnimatorsEnabled()

@Composable
private fun SpeedGauge(liveMbps: Double?) {
    val animationsEnabled = networkAnimationsEnabled()
    val primary = MaterialTheme.colorScheme.primary
    val muted = MaterialTheme.colorScheme.surfaceVariant
    val fraction by animateFloatAsState(
        targetValue = liveMbps?.let { (ln1p(it) / ln1p(1_000.0)).toFloat().coerceIn(0f, 1f) } ?: 0f,
        animationSpec = if (animationsEnabled) tween(260) else snap(),
        label = "Скорость",
    )
    Box(Modifier.size(158.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(142.dp)) {
            val stroke = Stroke(7.dp.toPx(), cap = StrokeCap.Round)
            val start = 135f
            val sweep = 270f
            drawArc(muted, start, sweep, useCenter = false, style = stroke)
            if (liveMbps != null) {
                drawArc(primary, start, sweep * fraction, useCenter = false, style = stroke)
                val angle = Math.toRadians((start + sweep * fraction).toDouble())
                val radius = size.minDimension / 2
                drawCircle(primary, 5.dp.toPx(), center + Offset((radius * cos(angle)).toFloat(), (radius * sin(angle)).toFloat()))
            }
        }
        if (liveMbps != null) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(formatSpeed(liveMbps), style = MaterialTheme.typography.headlineSmall)
                Text("Мбит/с", style = MaterialTheme.typography.labelMedium)
            }
        } else if (animationsEnabled) {
            CircularProgressIndicator(Modifier.size(34.dp), strokeWidth = 3.dp)
        } else {
            Text("Измеряем…", style = MaterialTheme.typography.labelMedium)
        }
    }
}

private fun formatSpeed(value: Double) = NumberFormat.getNumberInstance().apply {
    maximumFractionDigits = 2
}.format(value)

private fun SpeedPhase.title() = when (this) {
    SpeedPhase.Latency -> "Измеряем задержку HTTPS"
    SpeedPhase.Download -> "Измеряем скачивание"
    SpeedPhase.Upload -> "Измеряем отдачу"
}

private fun SpeedFailure.message() = when (this) {
    SpeedFailure.RouteChanged -> "Подключение изменилось. Начните замер заново."
    SpeedFailure.NoConnection -> "Не удалось завершить замер. Проверьте подключение."
    SpeedFailure.Timeout -> "Время измерения истекло."
    SpeedFailure.Unauthorized -> "Сессия LumaWork больше не действует. Войдите снова."
    SpeedFailure.RateLimited -> "Сервис ограничил число замеров. Попробуйте позже."
    SpeedFailure.InvalidResponse -> "Не удалось получить полный результат измерения."
}
