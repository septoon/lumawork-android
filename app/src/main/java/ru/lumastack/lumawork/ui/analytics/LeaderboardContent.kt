package ru.lumastack.lumawork.ui.analytics

import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.BorderStroke
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import java.text.NumberFormat
import java.util.Locale
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import ru.lumastack.lumawork.data.analytics.*
import ru.lumastack.lumawork.domain.analytics.*
import ru.lumastack.lumawork.ui.adaptive.AppWidthClass
import ru.lumastack.lumawork.ui.shell.AppHeaderActions
import ru.lumastack.lumawork.ui.simpleone.SimpleOneUiState
import ru.lumastack.lumawork.ui.theme.*
import java.time.Instant
import java.time.format.DateTimeFormatter

internal fun leaderboardStacksRows(widthDp: Float, fontScale: Float): Boolean =
    widthDp / fontScale.coerceAtLeast(1f) < 305f

private val russian = Locale.forLanguageTag("ru-RU")
private val syncDate = DateTimeFormatter.ofPattern("d MMM yyyy 'г.'", russian).withZone(workStatisticsZone)
private val cacheDate = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm", russian).withZone(workStatisticsZone)

@Composable
fun AnalyticsRoute(repository: LeaderboardRepository, publication: WorkStatisticsSyncCoordinator?, state: SimpleOneUiState,
    widthClass: AppWidthClass, onRefresh: () -> Unit) {
    val access by repository.access.state.collectAsStateWithLifecycle()
    val ranking by repository.state.collectAsStateWithLifecycle()
    var selectedRanking by remember { mutableStateOf(false) }
    var cityMenu by remember { mutableStateOf(false) }
    val enabled = access.owner?.let(repository.access::allows) == true
    val listState = rememberLazyListState()
    val savedState = rememberSaveableStateHolder()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val snackbar = remember { SnackbarHostState() }
    val notice by publication?.notice?.collectAsStateWithLifecycle() ?: remember { mutableStateOf(null) }
    val publicationRevision by publication?.publicationRevision?.collectAsStateWithLifecycle() ?: remember { mutableLongStateOf(0L) }
    LaunchedEffect(notice) { notice?.let { snackbar.showSnackbar(it) } }
    LaunchedEffect(enabled) { if (!enabled) { selectedRanking = false; cityMenu = false } }
    LaunchedEffect(enabled, selectedRanking, state.isAuthorized, publicationRevision) {
        if (enabled && selectedRanking && state.isAuthorized) repository.refresh()
    }
    LaunchedEffect(repository, lifecycle, selectedRanking) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                repository.access.refresh()
                delay(30_000)
                val current = repository.state.value
                if (selectedRanking && repository.access.state.value.enabled == true &&
                    !current.isLoading && !current.isPaging && !current.citySelectionRequired &&
                    (current.response?.items?.size ?: 0) <= 50) repository.refresh()
            }
        }
    }
    if (enabled) AppHeaderActions(title = {
        AppSegmentedControl(listOf("Статистика", "Рейтинг"), if (selectedRanking) 1 else 0,
            onSelect = { selectedRanking = it == 1 }, pill = true)
    }, actions = {
        if (selectedRanking) Box {
            val title = ranking.cities.firstOrNull { it.key == ranking.filter.city }?.title ?: ranking.filter.city
            OutlinedButton(onClick = { cityMenu = true }, modifier = Modifier.widthIn(max = 86.dp)
                .semantics { contentDescription = "Город: $title" },
                contentPadding = PaddingValues(horizontal = 9.dp), border = BorderStroke(1.dp, AppSurfaces.border)) {
                Icon(Icons.Default.LocationOn, null, Modifier.size(17.dp))
                Text(title, Modifier.padding(start = 3.dp), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall)
            }
            DropdownMenu(expanded = cityMenu, onDismissRequest = { cityMenu = false }, modifier = Modifier.heightIn(max = 420.dp)) {
                ranking.cities.forEach { city ->
                    DropdownMenuItem(text = { Text(city.title) }, onClick = {
                        cityMenu = false; repository.select(ranking.filter.copy(city = city.key))
                    }, trailingIcon = { if (ranking.filter.city == city.key) Icon(Icons.Default.Check, "Выбрано") })
                }
            }
        }
    })
    Box(Modifier.fillMaxSize()) {
        if (enabled && selectedRanking) {
            if (!state.isAuthorized) Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                Text("Для рейтинга войдите в SimpleOne в разделе «Заявки».", textAlign = TextAlign.Center)
            } else LeaderboardContent(ranking, listState,
                onFilter = { repository.select(it) }, onRefresh = { repository.refresh() }, onNext = { repository.loadNext() }, onCity = { cityMenu = true })
        } else savedState.SaveableStateProvider("statistics") { AnalyticsScreen(state, widthClass, onRefresh) }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
    }
}

@Composable
internal fun LeaderboardContent(state: LeaderboardState, listState: LazyListState = rememberLazyListState(),
    onFilter: (LeaderboardFilter) -> Unit, onRefresh: () -> Unit, onNext: () -> Unit, onCity: () -> Unit) {
    val fontScale = LocalDensity.current.fontScale
    AppRefreshContainer(Modifier.fillMaxSize().background(appScreenBackground()),
        isRefreshing = state.isLoading && state.response != null, onRefresh = onRefresh) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            BoxWithConstraints(Modifier.widthIn(max = 832.dp).fillMaxSize().padding(horizontal = 16.dp)) {
                RankingList(state, listState, leaderboardStacksRows(maxWidth.value, fontScale),
                    onFilter, onRefresh, onNext, onCity)
            }
        }
    }
}

@Composable
private fun RankingMenu(titles: List<String>, selected: Int, label: String, onSelect: (Int) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { expanded = true }, contentPadding = PaddingValues(0.dp),
            modifier = Modifier.semantics { contentDescription = "$label: ${titles[selected]}" }) {
            Text(titles[selected], fontSize = 15.sp, modifier = Modifier.weight(1f, fill = false))
            Icon(Icons.Default.KeyboardArrowDown, contentDescription = null, modifier = Modifier.padding(start = 4.dp).size(18.dp))
        }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            titles.forEachIndexed { index, title ->
                DropdownMenuItem(text = { Text(title) }, trailingIcon = { if (index == selected) Icon(Icons.Default.Check, "Выбрано") },
                    onClick = { expanded = false; onSelect(index) })
            }
        }
    }
}

@Composable
private fun RankingList(state: LeaderboardState, scroll: LazyListState, stacked: Boolean,
    onFilter: (LeaderboardFilter) -> Unit, onRefresh: () -> Unit, onNext: () -> Unit, onCity: () -> Unit) {
    val response = state.response
    val filter = state.filter
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    LaunchedEffect(filter) { scroll.scrollToItem(0) }
    LazyColumn(Modifier.fillMaxSize(), state = scroll, contentPadding = PaddingValues(top = 12.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item("filters") {
            val category: @Composable () -> Unit = {
                RankingMenu(LeaderboardCategory.entries.map { it.title }, filter.category.ordinal, "Тип оборудования") {
                    onFilter(filter.copy(category = LeaderboardCategory.entries[it]))
                }
            }
            val period: @Composable () -> Unit = {
                RankingMenu(LeaderboardPeriod.entries.map { it.title }, filter.period.ordinal, "Период") {
                    onFilter(filter.copy(period = LeaderboardPeriod.entries[it]))
                }
            }
            if (stacked) Column { category(); period() }
            else Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.weight(1f)) { category() }
                Box(Modifier.weight(1.35f), contentAlignment = Alignment.CenterEnd) { period() }
            }
        }
        item("title") {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Рейтинг пользователей", fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                if (state.isSaved && state.savedAt != null) {
                    Text("Сохранённые данные · ${cacheDate.format(Instant.parse(state.savedAt))}",
                        style = MaterialTheme.typography.bodySmall, color = muted)
                }
            }
        }
        if (state.error != null) item("error") {
            Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(state.error, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = if (state.citySelectionRequired) onCity else onRefresh) { Text(if (state.citySelectionRequired) "Выбрать город" else "Повторить") }
            }
        }
        if (state.isLoading && response == null) {
            item("own-placeholder") { RankingSkeleton(own = true) }
            items(8, key = { "skeleton:$it" }) { RankingSkeleton() }
        } else if (response != null) {
            response.me?.let { me ->
                item("me") {
                    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.primary.copy(alpha = .07f),
                        RoundedCornerShape(14.dp)).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Моя позиция", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = muted)
                        RankingRow(me, stacked)
                    }
                }
            }
            if (!stacked) item("columns") {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Место", Modifier.width(48.dp), textAlign = TextAlign.Center, color = muted, style = MaterialTheme.typography.labelMedium)
                    Text("Инженер", Modifier.weight(1f), color = muted, style = MaterialTheme.typography.labelMedium)
                    Text("Заявок", Modifier.widthIn(min = 64.dp), textAlign = TextAlign.End, color = muted, style = MaterialTheme.typography.labelMedium)
                }
            }
            if (response.items.isEmpty()) item("empty") {
                Text("Нет пользователей по выбранным фильтрам.", style = MaterialTheme.typography.bodyMedium, color = muted)
            }
            items(response.items, key = { "user:${it.userId}" }) { entry ->
                Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    RankingRow(entry, stacked)
                    HorizontalDivider(color = AppSurfaces.border)
                }
            }
            if (response.nextOffset != null && !state.citySelectionRequired) item("more") {
                TextButton(onClick = onNext, enabled = !state.isPaging, modifier = Modifier.fillMaxWidth()) {
                    if (state.isPaging) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                    else Text("Показать ещё")
                }
            }
        }
    }
}

@Composable
private fun RankingRow(entry: LeaderboardEntry, stacked: Boolean) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val value = remember(entry.value) { entry.value?.let { NumberFormat.getIntegerInstance(russian).format(it) } ?: "Нет данных" }
    val engineer: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(entry.displayName, fontSize = 15.sp, lineHeight = 20.sp,
                fontWeight = if (entry.isCurrentUser) FontWeight.SemiBold else FontWeight.Medium)
            entry.sourceSyncedAt?.let {
                Text("SO · ${syncDate.format(Instant.parse(it))}", fontSize = 11.sp, lineHeight = 14.sp, color = muted)
            }
        }
    }
    val score: @Composable () -> Unit = {
        Text(value, Modifier.widthIn(min = 64.dp).semantics { contentDescription = if (entry.hasData) "Заявок: $value" else value },
            textAlign = TextAlign.End, fontSize = if (entry.hasData) 15.sp else 12.sp,
            color = if (entry.hasData) MaterialTheme.colorScheme.onSurface else muted,
            fontWeight = if (entry.hasData) FontWeight.SemiBold else FontWeight.Normal)
    }
    val modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics(mergeDescendants = true) {}
    if (stacked) Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            RankingPlace(entry.rank)
            score()
        }
        engineer()
    } else Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        RankingPlace(entry.rank)
        Box(Modifier.weight(1f)) { engineer() }
        score()
    }
}

@Composable
private fun RankingPlace(rank: Int?) {
    Box(Modifier.width(48.dp).clearAndSetSemantics { contentDescription = rank?.let { "$it место" } ?: "Без места" },
        contentAlignment = Alignment.Center) {
        if (rank in 1..3) {
            val color = when (rank) { 1 -> Color(0xFFE8B02E); 2 -> Color(0xFFA8B3C2); else -> Color(0xFFBA6E3B) }
            Canvas(Modifier.size(32.dp, 36.dp)) {
                val scale = size.width / 32f
                fun polygon(vararg points: Int): Path = Path().apply {
                    moveTo(points[0] * scale, points[1] * scale)
                    for (i in 2 until points.size step 2) lineTo(points[i] * scale, points[i + 1] * scale)
                    close()
                }
                drawPath(polygon(8,1, 24,1, 20,9, 12,9), color)
                drawPath(polygon(6,2, 13,15, 7,18, 1,9), color)
                drawPath(polygon(26,2, 31,9, 25,18, 19,15), color)
                val disc = Path().apply { addOval(androidx.compose.ui.geometry.Rect(Offset(16*scale, 26*scale), 10*scale)) }
                val star = polygon(16,19, 18,24, 23,24, 19,27, 20,32, 16,29, 12,32, 13,27, 9,24, 14,24)
                drawPath(Path.combine(androidx.compose.ui.graphics.PathOperation.Difference, disc, star), color)
            }
        } else Text(rank?.toString() ?: "—", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun RankingSkeleton(own: Boolean = false) {
    val transition = rememberInfiniteTransition(label = "leaderboard-loading")
    val phase by transition.animateFloat(-1f, 2f, infiniteRepeatable(tween(1500, easing = LinearEasing)), label = "ranking-shimmer")
    val base = MaterialTheme.colorScheme.onSurface.copy(alpha = .06f)
    val light = MaterialTheme.colorScheme.onSurface.copy(alpha = .13f)
    BoxWithConstraints(Modifier.fillMaxWidth().height(if (own) 120.dp else 72.dp).clip(RoundedCornerShape(16.dp)).background(AppSurfaces.card)
        .clearAndSetSemantics { contentDescription = if (own) "Загружается ваша позиция" else "Загружается рейтинг" }) {
        val pixels = with(LocalDensity.current) { maxWidth.toPx() }
        val brush = Brush.linearGradient(listOf(base, light, base), Offset(pixels * (phase - .4f), 0f), Offset(pixels * (phase + .4f), 0f))
        Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.Center) {
            if (own) Spacer(Modifier.width(120.dp).height(12.dp).background(brush, RoundedCornerShape(4.dp)))
            Row(Modifier.fillMaxWidth().padding(top = if (own) 16.dp else 0.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Spacer(Modifier.size(32.dp).background(brush, RoundedCornerShape(10.dp)))
                Spacer(Modifier.weight(1f).height(14.dp).background(brush, RoundedCornerShape(4.dp)))
                Spacer(Modifier.width(56.dp).height(18.dp).background(brush, RoundedCornerShape(4.dp)))
            }
        }
    }
}
