package ru.lumastack.lumawork.ui.network

import android.animation.ValueAnimator
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.NumberFormat
import kotlin.math.cos
import kotlin.math.ln1p
import kotlin.math.sin
import okhttp3.HttpUrl
import ru.lumastack.lumawork.data.network.NetworkSnapshot
import ru.lumastack.lumawork.data.network.NetworkTransport
import ru.lumastack.lumawork.data.network.SpeedFailure
import ru.lumastack.lumawork.data.network.SpeedPhase

private val displayedTransports = listOf(NetworkTransport.Cellular, NetworkTransport.Wifi, NetworkTransport.Ethernet)

@Composable
internal fun NetworkConnectionsScreen(snapshot: NetworkSnapshot, modifier: Modifier) {
    Column(
        modifier.verticalScroll(rememberScrollState()).padding(networkPadding),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        NetworkCard {
            Text("Активный маршрут", style = MaterialTheme.typography.titleMedium)
            val route = snapshot.activeRoute
            Text(if (route == null) "Android не показывает активный маршрут."
                else listOfNotNull(route.transport.label(), route.interfaceName).joinToString(" · "))
            if (route != null) Text(snapshot.internet.label(), style = MaterialTheme.typography.bodyMedium)
            route?.let {
                val gateways = snapshot.defaultProperties.gateways
                if (gateways.isNotEmpty()) NetworkField("Шлюз", gateways.joinToString("\n"))
            }
        }
        displayedTransports.forEach { transport ->
            val links = snapshot.connections.filter { it.transport == transport }
            NetworkCard {
                Text(transport.label(), style = MaterialTheme.typography.titleMedium)
                if (links.isEmpty()) {
                    val message = if (transport == NetworkTransport.Ethernet && snapshot.ethernetClients.isNotEmpty())
                        "Ожидаем IP-адрес."
                    else "Android не показывает подключение."
                    Text(message, style = MaterialTheme.typography.bodyMedium)
                }
                links.forEachIndexed { index, link ->
                    if (index > 0) HorizontalDivider()
                    Text(link.internet.label(), style = MaterialTheme.typography.bodyMedium)
                    link.interfaceName?.let { NetworkField("Интерфейс", it) }
                    val properties = link.properties
                    if (properties.addresses.isEmpty()) Text("IP не получен.", style = MaterialTheme.typography.bodyMedium)
                    listOf(true, false).forEach { ipv4 ->
                        val addresses = properties.addresses.filter { it.ipv4 == ipv4 }
                        if (addresses.isNotEmpty()) NetworkField(if (ipv4) "IPv4" else "IPv6",
                            addresses.joinToString("\n") { "${it.address}/${it.prefixLength}" })
                    }
                    if (properties.gateways.isNotEmpty()) NetworkField("Шлюз", properties.gateways.joinToString("\n"))
                    if (properties.dnsServers.isNotEmpty()) NetworkField("DNS", properties.dnsServers.joinToString("\n"))
                    properties.dhcpServer?.let { NetworkField("DHCP-сервер", it) }
                    link.speedMbps?.let { NetworkField("Скорость линка", "$it Мбит/с") }
                    NetworkField("MAC", link.macAddress ?: "Android не показывает")
                }
            }
        }
    }
}

@Composable
internal fun NetworkSpeedScreen(
    snapshot: NetworkSnapshot,
    endpoint: HttpUrl?,
    token: String?,
    model: NetworkViewModel,
    modifier: Modifier,
) {
    val state by model.speed.collectAsStateWithLifecycle()
    val phase = state.phase
    val route = snapshot.activeRoute
    DisposableEffect(model, token) { onDispose { model.cancelSpeed() } }

    Column(
        modifier.verticalScroll(rememberScrollState()).padding(networkPadding),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        NetworkCard {
            Text("Замер скорости", style = MaterialTheme.typography.titleMedium)
            Text("Один замер использует около 12 МБ. При раздаче и подключении через мобильную сеть или VPN может расходоваться мобильный трафик.",
                style = MaterialTheme.typography.bodyMedium)
            val transport = state.transport ?: route?.transport
            transport?.let { NetworkField(if (state.transport == null) "Маршрут" else "Маршрут замера", it.label()) }
            if (phase == null) {
                val reason = when {
                    endpoint == null -> "Замер пока недоступен."
                    token.isNullOrBlank() -> "Для замера нужна действующая сессия LumaWork."
                    route == null -> "Подключитесь к интернету для замера."
                    else -> null
                }
                reason?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                Button(
                    enabled = reason == null,
                    onClick = {
                        if (route != null && endpoint != null && !token.isNullOrBlank()) model.startSpeed(endpoint, token, route)
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Начать замер") }
            } else {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { SpeedGauge(state.liveMbps) }
                Text(phase.title(), style = MaterialTheme.typography.titleSmall)
                OutlinedButton(onClick = model::cancelSpeed, modifier = Modifier.fillMaxWidth()) { Text("Отменить") }
            }
            state.failure?.let { Text(it.message(), color = MaterialTheme.colorScheme.error) }
            if (state.cancelled) Text("Замер отменён.")
        }
        if (phase != null || state.latencyMs != null || state.downloadMbps != null || state.uploadMbps != null) {
            NetworkCard {
                Text("Результаты", style = MaterialTheme.typography.titleMedium)
                NetworkField("Задержка", state.latencyMs?.let { "${formatSpeed(it)} мс" } ?: "Ожидает замера")
                NetworkField("Скачивание", state.downloadMbps?.let { "${formatSpeed(it)} Мбит/с" } ?: "Ожидает замера")
                NetworkField("Отдача", state.uploadMbps?.let { "${formatSpeed(it)} Мбит/с" } ?: "Ожидает замера")
            }
        }
    }
}

@Composable
private fun SpeedGauge(liveMbps: Double?) {
    val animationsEnabled = ValueAnimator.areAnimatorsEnabled()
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
    SpeedPhase.Latency -> "Измеряем задержку (TTFB)"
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
