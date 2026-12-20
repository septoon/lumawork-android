package ru.lumastack.lumawork.ui.requests

import ru.lumastack.lumawork.ui.theme.AppContentHorizontalPadding
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DateRangePicker
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.Icon
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material3.rememberDateRangePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.layout.layout
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import ru.lumastack.lumawork.domain.requests.ClosedRequestsItem
import ru.lumastack.lumawork.domain.requests.ClosedRequestsPeriod
import ru.lumastack.lumawork.domain.requests.closedAddress
import ru.lumastack.lumawork.domain.requests.closedCustomer
import ru.lumastack.lumawork.domain.requests.closedRequestType
import ru.lumastack.lumawork.domain.requests.closedRequestsDayTitle
import ru.lumastack.lumawork.domain.requests.closedTerminalId
import ru.lumastack.lumawork.domain.requests.defaultClosedRequestsPeriod
import ru.lumastack.lumawork.domain.requests.isClosedReturnEquipment
import ru.lumastack.lumawork.domain.requests.normalizedClosedAddress
import ru.lumastack.lumawork.domain.requests.queryClosedRequests
import ru.lumastack.lumawork.domain.simpleone.formatSlaStatus
import ru.lumastack.lumawork.domain.simpleone.SimpleOneRequest
import ru.lumastack.lumawork.ui.adaptive.AppWidthClass
import ru.lumastack.lumawork.ui.theme.AppTextField
import ru.lumastack.lumawork.ui.theme.AppCard
import ru.lumastack.lumawork.ui.theme.AppSurfaces

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ClosedRequestsContent(
    prepared: List<ClosedRequestsItem>,
    query: String,
    onQueryChange: (String) -> Unit,
    isLoading: Boolean,
    hasArchive: Boolean,
    offline: Boolean,
    authorized: Boolean,
    onOpenRequest: (SimpleOneRequest) -> Unit,
    onOpenTerminal: (String) -> Unit,
    modifier: Modifier = Modifier,
    personalComment: @Composable (SimpleOneRequest) -> Unit = {},
    widthClass: AppWidthClass = AppWidthClass.Compact,
    loadingText: String? = null,
) {
    val columns = if (widthClass == AppWidthClass.Compact) 1 else 2
    val today = LocalDate.now()
    val automaticPeriod = remember(prepared, today) { defaultClosedRequestsPeriod(prepared, today) }
    var startDay by rememberSaveable { mutableStateOf<String?>(null) }
    var endDay by rememberSaveable { mutableStateOf<String?>(null) }
    val chosenPeriod = remember(startDay, endDay) {
        startDay?.let { start -> endDay?.let { end -> ClosedRequestsPeriod.between(LocalDate.parse(start), LocalDate.parse(end)) } }
    }
    val period = chosenPeriod ?: automaticPeriod
    val filtered = remember(prepared, query, period) { queryClosedRequests(prepared, query, period) }
    var page by rememberSaveable { mutableIntStateOf(1) }
    val pages = maxOf(1, (filtered.size + 29) / 30)
    val safePage = page.coerceIn(1, pages)
    val visible = remember(filtered, safePage) {
        val start = (safePage - 1) * 30
        filtered.subList(start, minOf(start + 30, filtered.size))
    }
    val groups = remember(visible, columns) {
        visible.groupBy { it.dayKey }.mapValues { (_, items) -> items.chunked(columns) }
    }
    val listState = rememberLazyListState()
    var showPeriodPicker by remember { mutableStateOf(false) }
    // A detail pop restores the saved page and offset. Reset only when the user changes the list.
    var previousQuery by rememberSaveable { mutableStateOf(query) }
    var previousPage by rememberSaveable { mutableIntStateOf(safePage) }
    LaunchedEffect(query, safePage) {
        if (previousQuery != query) {
            previousQuery = query
            page = 1
            previousPage = 1
            listState.scrollToItem(0)
        } else if (previousPage != safePage) {
            previousPage = safePage
            listState.scrollToItem(0)
        }
    }
    LazyColumn(
        state = listState, modifier = modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = AppContentHorizontalPadding, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "closed-search") {
            AppTextField(value = query, onValueChange = onQueryChange, label = "Поиск по заявкам",
                search = true, singleLine = true, modifier = Modifier.fillMaxWidth())
        }
        item(key = "closed-header") {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween) {
                Column(Modifier.weight(1f)) {
                    Text("Закрытые заявки", style = MaterialTheme.typography.titleLarge)
                    Text("${filtered.size} из ${prepared.size}", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                TextButton(onClick = { showPeriodPicker = true }, enabled = automaticPeriod != null,
                    shape = RoundedCornerShape(50), colors = androidx.compose.material3.ButtonDefaults.textButtonColors(
                        containerColor = MaterialTheme.colorScheme.primary.copy(alpha = .10f)),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)) {
                    Icon(Icons.Default.DateRange, contentDescription = null, modifier = Modifier.size(15.dp))
                    Text(when {
                        query.isNotBlank() -> "Весь архив"
                        chosenPeriod == null && period == ClosedRequestsPeriod(today.minusDays(1), today) -> "Сегодня и вчера"
                        period == null -> "Выбрать дату"
                        period.start == period.end -> period.start.format(PERIOD_FORMAT)
                        else -> "${period.start.format(PERIOD_FORMAT)}–${period.end.format(PERIOD_FORMAT)}"
                    }, Modifier.padding(start = 7.dp), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold)
                }
            }
        }
        if ((offline || !authorized) && hasArchive) item(key = "closed-offline") {
            Text(if (offline) "Сохранённый архив. Нет подключения к интернету." else "Сохранённый архив. Войдите в SimpleOne для обновления.",
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        if (filtered.isEmpty()) item(key = "closed-empty") {
            AppCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (isLoading && !hasArchive) RequestLoadingTitle(true, text = loadingText ?: "Обновляю список заявок")
                    else Text(when {
                        !hasArchive && offline -> "Для загрузки архива нужно подключение к интернету."
                        !hasArchive && !authorized -> "Войдите в SimpleOne, чтобы загрузить архив."
                        query.isNotBlank() -> "Ничего не найдено"
                        else -> "За выбранную дату заявок нет"
                    }, fontWeight = FontWeight.SemiBold)
                    if (hasArchive) Text(if (query.isNotBlank())
                        "Поиск выполнен по всему архиву. Измените запрос."
                    else "Выберите другой период или воспользуйтесь поиском по всему архиву.",
                        style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        groups.forEach { (dayKey, rows) ->
            stickyHeader(key = "closed-day-$dayKey") {
                val first = rows.first().first()
                val day = first.day
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(closedRequestsDayTitle(day, first.timeText, today), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    if (day != null) Text(day.format(DAY_CAPTION_FORMAT).replaceFirstChar { it.titlecase(Locale.forLanguageTag("ru-RU")) }, style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            items(rows, key = { "closed-record-${it.first().request.id}" }, contentType = { "closed-record" }) { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    row.forEach { item ->
                        ClosedRequestCard(item, { onOpenRequest(item.request) }, onOpenTerminal, personalComment,
                            compact = columns > 1, modifier = Modifier.weight(1f))
                    }
                    if (row.size < columns) androidx.compose.foundation.layout.Spacer(Modifier.weight(1f))
                }
            }
        }
        if (pages > 1) item(key = "closed-pagination") {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { page = safePage - 1 }, enabled = safePage > 1) { Text("‹") }
                    val first = maxOf(1, minOf(safePage - 2, pages - 4))
                    (first..minOf(pages, first + 4)).forEach { number ->
                        TextButton(onClick = { page = number }) {
                            Text(number.toString(), fontWeight = if (number == safePage) FontWeight.Bold else FontWeight.Normal)
                        }
                    }
                    TextButton(onClick = { page = safePage + 1 }, enabled = safePage < pages) { Text("›") }
                }
                Text("Страница $safePage из $pages • ${visible.size} заявок", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    if (showPeriodPicker) {
        val days = prepared.mapNotNull { it.day }
        if (days.isNotEmpty()) ClosedRequestsPeriodDialog(
            available = ClosedRequestsPeriod(days.min(), days.max()), selected = period,
            onDismiss = { showPeriodPicker = false },
            onApply = { selected ->
                if (selected != chosenPeriod) {
                    startDay = selected?.start?.toString()
                    endDay = selected?.end?.toString()
                    page = 1
                    previousPage = 1
                    listState.requestScrollToItem(0)
                }
                showPeriodPicker = false
            },
        )
    }
}

@Composable
private fun ClosedRequestCard(
    item: ClosedRequestsItem, onClick: () -> Unit, onOpenTerminal: (String) -> Unit,
    personalComment: @Composable (SimpleOneRequest) -> Unit,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    val request = item.request
    val isReturn = isClosedReturnEquipment(request.closedRequestType())
    RequestStatusCard(item.statusText, closed = true, onClick = onClick, compact = compact, modifier = modifier) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(request.incomingNumber.ifBlank { request.number }, fontWeight = FontWeight.SemiBold,
                style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            Surface(shape = RoundedCornerShape(50), color = closedTypeColor(item.typeText)) {
                Text(item.typeText.ifBlank { "Тип не указан" }, Modifier.widthIn(max = if (compact) 110.dp else 150.dp).padding(horizontal = 10.dp, vertical = 4.dp),
                    color = Color.White, style = MaterialTheme.typography.labelSmall)
            }
        }
        ClosedCardRow(item.timeTitle, item.timeText.ifBlank { "Информация отсутствует" })
        if (!isReturn) {
            request.closedCustomer().takeIf { it.isNotBlank() }?.let { ClosedCardRow("Заказчик", it) }
            request.closedAddress().takeIf { it.isNotBlank() }?.let {
                Column {
                    Text("Адрес", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    val address = remember(it) { normalizedClosedAddress(it) }
                    Text(address, Modifier.requestAddressActions(address), style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 18.sp), fontWeight = FontWeight.SemiBold)
                }
            }
        }
        request.closedTerminalId().takeIf { it.isNotBlank() }?.let { terminal ->
            RequestTerminalRow(terminal, onOpenTerminal)
        }
        personalComment(request)
    }
}

@Composable
internal fun RequestStatusCard(
    status: String,
    closed: Boolean,
    onClick: (() -> Unit)? = null,
    compact: Boolean,
    modifier: Modifier = Modifier,
    border: BorderStroke? = null,
    compactStatus: Boolean = false,
    slaRemaining: Duration? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(28.dp)
    val cardFill = AppSurfaces.card.copy(alpha = 1f)
    val colors = CardDefaults.cardColors(containerColor = requestStatusColor(status, closed),
        contentColor = MaterialTheme.colorScheme.onSurface)
    val cardContent: @Composable ColumnScope.() -> Unit = {
        Surface(shape = shape, color = cardFill, border = BorderStroke(1.dp, AppSurfaces.border)) {
            Column(Modifier.fillMaxWidth().padding(top = if (slaRemaining != null) 12.dp else 0.dp)
                .padding(if (compact) 12.dp else 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
        }
        Text(status, Modifier.fillMaxWidth().heightIn(min = if (compactStatus) 22.dp else 24.dp)
            .padding(horizontal = 14.dp, vertical = 3.dp),
            textAlign = TextAlign.Center, color = requestStatusTextColor(status),
            style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold)
    }
    Column(modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        if (slaRemaining != null) RequestSlaBadge(slaRemaining, cardFill)
        if (onClick == null) {
            AppCard(modifier = Modifier.fillMaxWidth(), shape = shape, border = border, colors = colors, content = cardContent)
        } else {
            AppCard(onClick = onClick, modifier = Modifier.fillMaxWidth(), shape = shape, border = border, colors = colors, content = cardContent)
        }
    }
}

@Composable
private fun RequestSlaBadge(remaining: Duration, cardFill: Color) {
    val tint = if (remaining.isNegative) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
    val shape = RoundedCornerShape(50)
    Text(
        text = formatSlaStatus(remaining),
        modifier = Modifier.zIndex(1f)
            .padding(horizontal = 16.dp)
            .layout { measurable, constraints ->
                val badge = measurable.measure(constraints)
                // Reserve half the measured height above the card and draw the other half over it.
                layout(badge.width, (badge.height + 1) / 2) { badge.placeRelative(0, 0) }
            }
            .background(tint.copy(alpha = .10f).compositeOver(cardFill), shape)
            .border(1.dp, tint.copy(alpha = .30f), shape)
            .padding(horizontal = 14.dp, vertical = 6.dp),
        color = tint,
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.Bold,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
internal fun ClosedCardRow(title: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, fontWeight = FontWeight.Medium)
        Text(value, Modifier.weight(1.4f), textAlign = TextAlign.End,
            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 18.sp), fontWeight = FontWeight.SemiBold)
    }
}

internal fun closedTypeColor(type: String): Color = when (type) {
    "Установка" -> Color(0xFF248557)
    "Демонтаж" -> Color(0xFFB83F3D)
    "Возврат ТО" -> Color(0xFFD16B21)
    "Сервисная" -> Color(0xFF2E6BC7)
    "Замена" -> Color(0xFF7552B8)
    else -> Color(0xFF57616B)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ClosedRequestsPeriodDialog(
    available: ClosedRequestsPeriod, selected: ClosedRequestsPeriod?, onDismiss: () -> Unit,
    onApply: (ClosedRequestsPeriod?) -> Unit,
    title: String = "Период закрытых заявок",
) {
    val initial = selected ?: ClosedRequestsPeriod(available.end, available.end)
    val selectableDates = remember(available) { object : SelectableDates {
        override fun isSelectableDate(utcTimeMillis: Long): Boolean = utcTimeMillis.closedUtcDay() in available
    } }
    val pickerState = rememberDateRangePickerState(
        initialSelectedStartDateMillis = initial.start.coerceIn(available.start, available.end).closedUtcMillis(),
        initialSelectedEndDateMillis = initial.end.coerceIn(available.start, available.end).closedUtcMillis(),
        yearRange = available.start.year..available.end.year, selectableDates = selectableDates,
    )
    DatePickerDialog(onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = {
                val start = pickerState.selectedStartDateMillis?.closedUtcDay()
                val end = pickerState.selectedEndDateMillis?.closedUtcDay() ?: start
                if (start != null && end != null) onApply(ClosedRequestsPeriod.between(start, end))
            }, enabled = pickerState.selectedStartDateMillis != null) { Text("Применить") }
        }, dismissButton = {
            Row {
                TextButton(onClick = { onApply(null) }) { Text("Сбросить") }
                TextButton(onClick = onDismiss) { Text("Отмена") }
            }
        }) {
        DateRangePicker(state = pickerState, modifier = Modifier.heightIn(max = 480.dp),
            title = { Text(title, Modifier.padding(16.dp)) }, showModeToggle = true)
    }
}

private fun LocalDate.closedUtcMillis(): Long = atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
private fun Long.closedUtcDay(): LocalDate = Instant.ofEpochMilli(this).atZone(ZoneOffset.UTC).toLocalDate()
private val PERIOD_FORMAT = DateTimeFormatter.ofPattern("dd.MM")
private val DAY_CAPTION_FORMAT = DateTimeFormatter.ofPattern("EEEE", Locale.forLanguageTag("ru-RU"))

internal fun requestStatusColor(status: String, closed: Boolean): Color {
    val value = status.lowercase()
    if (listOf("ожидан", "waiting", "pending").any(value::contains)) return Color(0xFFF28C1C)
    if (!closed) return Color(0xFFBD332E)
    if (listOf("выполн", "закрыт", "done", "closed").any(value::contains)) return Color(0xFF1F6EC7)
    if (listOf("работ", "progress", "active").any(value::contains)) return Color(0xFF0A7A30)
    if (listOf("отказ", "отклон", "cancel", "reject").any(value::contains)) return Color(0xFFBD332E)
    return Color(0xFF57616B)
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun RequestTerminalRow(terminal: String, onOpenTerminal: (String) -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("ID терминала", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, fontWeight = FontWeight.Medium)
        Text(terminal, modifier = Modifier.weight(1f).then(Modifier.combinedClickable(
            onClick = {
                val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("ID терминала", terminal))
                if (android.os.Build.VERSION.SDK_INT < 33) android.widget.Toast.makeText(context, "ID терминала скопирован", android.widget.Toast.LENGTH_SHORT).show()
            }, onClickLabel = "Скопировать ID терминала", onLongClick = { onOpenTerminal(terminal) },
            onLongClickLabel = "Открыть складские заявки")),
            textAlign = androidx.compose.ui.text.style.TextAlign.End, textDecoration = androidx.compose.ui.text.style.TextDecoration.Underline,
            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 18.sp), fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary)
    }
}

internal fun requestStatusTextColor(status: String): Color =
    if (listOf("ожидан", "waiting", "pending").any(status.lowercase()::contains)) Color(0xFF2B1C08) else Color.White
