package ru.lumastack.lumawork.ui.network

import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import java.text.NumberFormat
import kotlin.math.ceil
import kotlinx.coroutines.delay
import okhttp3.HttpUrl
import ru.lumastack.lumawork.data.network.InternetState
import ru.lumastack.lumawork.data.network.LatencyReading
import ru.lumastack.lumawork.data.network.LatencyWindowMillis
import ru.lumastack.lumawork.data.network.NetworkSnapshot
import ru.lumastack.lumawork.data.network.NetworkTransport
import ru.lumastack.lumawork.data.network.latencySegments
import ru.lumastack.lumawork.data.network.latencyTarget
import ru.lumastack.lumawork.data.network.withinLatencyWindow

@Composable
internal fun rememberConnectionTime(): Long {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                now = SystemClock.elapsedRealtime()
                delay(1_000)
            }
        }
    }
    return now
}

@Composable
internal fun NetworkConnectionDiagnostics(
    snapshot: NetworkSnapshot,
    transport: NetworkTransport,
    endpoint: HttpUrl?,
    token: String?,
    model: NetworkViewModel,
    now: Long,
) {
    val target = snapshot.latencyTarget(transport)
    val speed by model.speed.collectAsStateWithLifecycle()
    val measuringSpeed = speed.phase != null
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var history by remember(target, transport, endpoint, token) { mutableStateOf(emptyList<LatencyReading>()) }
    var routeAvailable by remember(target, transport, endpoint, token) { mutableStateOf(true) }
    LaunchedEffect(lifecycle, model, target, endpoint, token, measuringSpeed) {
        if (target != null && endpoint != null && !token.isNullOrBlank() && !measuringSpeed) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                model.latencyReadings(target, endpoint, token).collect { reading ->
                    routeAvailable = reading != null
                    history = if (reading == null) emptyList() else history.withinLatencyWindow(reading.atMillis) + reading
                }
            }
        }
    }

    val readings = history.withinLatencyWindow(now)
    val last = readings.lastOrNull()
    val lastMillis = last?.millis
    val connected = lastMillis != null
    val canCollect = target != null && endpoint != null && !token.isNullOrBlank() && routeAvailable
    val captivePortal = snapshot.connectionsForDisplay(transport).let { links ->
        val connection = links.firstOrNull { it.route != null && it.route == target?.route } ?: links.singleOrNull()
        connection?.internet == InternetState.CaptivePortal
    }
    val statusText = when {
        connected -> "Доступ подтверждён по HTTPS"
        captivePortal -> "Требуется вход в сеть"
        last != null -> "Проверка HTTPS не удалась"
        !canCollect -> "Нет данных"
        measuringSpeed -> "Пауза на время замера скорости"
        else -> "Ожидаем первую проверку"
    }
    val colors = MaterialTheme.colorScheme
    NetworkCard {
        Row(horizontalArrangement = Arrangement.spacedBy(9.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(if (connected) Icons.Outlined.CheckCircle else Icons.Outlined.Info, null, Modifier.size(19.dp),
                tint = if (connected) colors.primary else colors.onSurfaceVariant)
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("Доступность интернета", style = MaterialTheme.typography.titleSmall)
                Text(statusText, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
        }
        HorizontalDivider()
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("История задержки", style = MaterialTheme.typography.titleSmall)
            Text("60 секунд", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
        if (readings.any { it.millis != null }) {
            LatencyChart(readings, now)
        } else {
            Text(if (last == null && canCollect && !measuringSpeed && !captivePortal) "Собираем данные" else "Нет данных",
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
        val failureCount = readings.count { it.millis == null }
        if (failureCount > 0) NetworkField("Неудачные проверки", failureCount.toString())
    }
}

@Composable
private fun LatencyChart(readings: List<LatencyReading>, now: Long) {
    val colors = MaterialTheme.colorScheme
    val maxMillis = (ceil(readings.maxOf { it.millis ?: 0.0 })).coerceAtLeast(1.0)
    val segments = remember(readings) { readings.latencySegments() }
    val latest = readings.lastOrNull { it.millis != null }?.millis
    val lastValue = latest?.let { NumberFormat.getNumberInstance().apply { maximumFractionDigits = 1 }.format(it) }
    if (lastValue != null) NetworkField("Последняя удачная проверка", "$lastValue мс")
    Text("${maxMillis.toLong()} мс", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
    Canvas(Modifier.fillMaxWidth().height(62.dp).padding(horizontal = 3.dp).semantics {
        contentDescription = "Задержка HTTPS за последние 60 секунд"
    }) {
        val frame = 3.dp.toPx()
        val axisHeight = size.height - frame * 2
        for (fraction in listOf(0f, .5f, 1f)) {
            val y = frame + axisHeight * fraction
            drawLine(colors.outlineVariant, Offset(0f, y), Offset(size.width, y), strokeWidth = 1.dp.toPx())
        }
        for (segment in segments) {
            val points = segment.map { reading ->
                val age = (now - reading.atMillis).coerceIn(0, LatencyWindowMillis)
                val x = size.width * (1f - age.toFloat() / LatencyWindowMillis)
                val y = frame + axisHeight * (1f - (requireNotNull(reading.millis) / maxMillis).toFloat())
                Offset(x, y)
            }
            points.zipWithNext().forEach { (from, to) -> drawLine(colors.primary, from, to, strokeWidth = 2.dp.toPx()) }
            points.forEach { drawCircle(colors.primary, radius = 2.dp.toPx(), center = it) }
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text("60 сек. назад", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        Text("Сейчас", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
    }
}
