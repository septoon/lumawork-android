package ru.lumastack.lumawork.ui.news

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import ru.lumastack.lumawork.BuildConfig
import ru.lumastack.lumawork.data.news.NewsArticle
import ru.lumastack.lumawork.data.news.NewsCover
import ru.lumastack.lumawork.data.news.NewsFailure
import ru.lumastack.lumawork.data.news.NewsRepository
import ru.lumastack.lumawork.data.news.NewsSummary
import ru.lumastack.lumawork.domain.model.AppSession
import ru.lumastack.lumawork.ui.adaptive.AppWidthClass
import ru.lumastack.lumawork.ui.adaptive.appContentWidthClass
import ru.lumastack.lumawork.ui.assistant.AssistantRichText
import ru.lumastack.lumawork.ui.theme.AppContentHorizontalPadding

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NewsRoute(session: AppSession, offline: Boolean) {
    val context = LocalContext.current
    val repository = remember(context, session.user.id, session.token) { NewsRepository(context, BuildConfig.API_ORIGIN, session) }
    var searchText by rememberSaveable(session.user.id) { mutableStateOf("") }
    val query = searchText.trim()
    var selectedId by rememberSaveable(session.user.id) { mutableStateOf<String?>(null) }
    var items by remember(repository, query) { mutableStateOf<List<NewsSummary>>(emptyList()) }
    var cursor by remember(repository, query) { mutableStateOf<String?>(null) }
    var didLoad by remember(repository, query) { mutableStateOf(false) }
    var loading by remember(repository, query) { mutableStateOf(true) }
    var paging by remember(repository, query) { mutableStateOf(false) }
    var error by remember(repository, query) { mutableStateOf<String?>(null) }
    var refreshRequest by remember(repository, query) { mutableIntStateOf(0) }
    var nextRequest by remember(repository, query, refreshRequest) { mutableIntStateOf(0) }
    val listState = rememberLazyGridState()
    val focus = LocalFocusManager.current

    LaunchedEffect(query) { listState.scrollToItem(0) }

    LaunchedEffect(repository, query, offline, refreshRequest) {
        loading = true
        paging = false
        cursor = null
        error = null
        try {
            if (query.isEmpty() && !didLoad) {
                repository.cachedFeed()?.let { cached ->
                    items = cached
                    didLoad = true
                }
            }
            if (offline) {
                error = if (query.isNotEmpty()) "Для поиска требуется подключение к интернету."
                    else "Нет подключения к интернету."
                return@LaunchedEffect
            }
            if (query.isNotEmpty()) delay(250)
            val page = repository.page(query, null)
            ensureActive()
            items = page.items.distinctBy(NewsSummary::id)
            cursor = page.nextCursor
            didLoad = true
            if (query.isEmpty()) repository.saveFeed(items)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (failure is NewsFailure.Http && failure.status in listOf(401, 403)) items = emptyList()
            error = newsError(failure)
        } finally {
            loading = false
        }
    }

    LaunchedEffect(repository, query, offline, refreshRequest, nextRequest) {
        val requested = cursor ?: return@LaunchedEffect
        if (nextRequest == 0 || offline || loading) return@LaunchedEffect
        paging = true
        error = null
        try {
            val page = repository.page(query, requested)
            ensureActive()
            items = (items + page.items).distinctBy(NewsSummary::id)
            cursor = page.nextCursor?.takeUnless { it == requested }
            if (query.isEmpty()) repository.saveFeed(items)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (failure is NewsFailure.Http && failure.status in listOf(401, 403)) {
                items = emptyList()
                cursor = null
            }
            if (failure is NewsFailure.Http && failure.code == "NEWS_INVALID_CURSOR") cursor = null
            error = newsError(failure)
        } finally {
            paging = false
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        val widthClass = appContentWidthClass(
            maxWidth.value.roundToInt(), maxHeight.value.roundToInt(), LocalDensity.current.fontScale,
        )
        val columns = if (widthClass == AppWidthClass.Compact) 1 else 2
        Column(Modifier.widthIn(max = 1080.dp).fillMaxSize()) {
            OutlinedTextField(
                value = searchText, onValueChange = { searchText = it }, singleLine = true,
                label = { Text("Поиск по новостям") },
                modifier = Modifier.fillMaxWidth().padding(horizontal = AppContentHorizontalPadding, vertical = 8.dp),
                trailingIcon = if (searchText.isNotEmpty()) { { TextButton(onClick = { searchText = "" }) { Text("Очистить") } } } else null,
            )
            PullToRefreshBox(isRefreshing = loading && didLoad, onRefresh = { if (!offline) refreshRequest++ },
                modifier = Modifier.fillMaxSize()) {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(columns),
                    state = listState, modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = AppContentHorizontalPadding, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    if (error != null) item(span = { GridItemSpan(maxLineSpan) }) {
                        NewsStatus(error.orEmpty(), retry = if (offline) null else { { refreshRequest++ } })
                    }
                    if (items.isEmpty() && loading) item(span = { GridItemSpan(maxLineSpan) }) {
                        Box { CircularProgressIndicator() }
                    }
                    if (items.isEmpty() && didLoad && !loading && error == null) item(span = { GridItemSpan(maxLineSpan) }) {
                        Text(if (query.isEmpty()) "Опубликованных новостей пока нет." else "По запросу ничего не найдено.")
                    }
                    items(items, key = NewsSummary::id) { item ->
                        Card(onClick = {
                            focus.clearFocus()
                            selectedId = item.id
                        }, modifier = Modifier.fillMaxWidth()) {
                            item.cover?.let { NewsCoverImage(it, repository, offline, ContentScale.Crop) }
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(item.headline, style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface,
                                    minLines = if (columns == 1) 1 else 2, maxLines = 3, overflow = TextOverflow.Ellipsis)
                                Text(newsDate(item.publishedAt), style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                    if (cursor != null && !offline) item(span = { GridItemSpan(maxLineSpan) }) {
                        Box(contentAlignment = Alignment.Center) {
                            Button(onClick = { nextRequest++ }, enabled = !loading && !paging) {
                                Text(if (paging) "Загрузка…" else "Загрузить ещё")
                            }
                        }
                    }
                }
            }
        }
    }

    selectedId?.let { id ->
        Dialog(
            onDismissRequest = { selectedId = null },
            properties = DialogProperties(
                usePlatformDefaultWidth = false, decorFitsSystemWindows = false, dismissOnClickOutside = false,
            ),
        ) {
            NewsArticleScreen(id, items.firstOrNull { it.id == id }, repository, offline,
                onBack = { selectedId = null }, onAccessLost = {
                    items = emptyList()
                    cursor = null
                    error = "Доступ к новостям закрыт."
                })
        }
    }
}

@Suppress("DEPRECATION")
@Composable
private fun NewsArticleScreen(
    id: String, summary: NewsSummary?, repository: NewsRepository, offline: Boolean,
    onBack: () -> Unit, onAccessLost: () -> Unit,
) {
    var article by remember(id, repository) { mutableStateOf<NewsArticle?>(null) }
    var error by remember(id, repository) { mutableStateOf<String?>(null) }
    var loading by remember(id, repository) { mutableStateOf(true) }
    var retry by remember(id, repository) { mutableIntStateOf(0) }
    var unavailable by remember(id, repository) { mutableStateOf(false) }
    val view = LocalView.current
    SideEffect {
        val window = (view.parent as DialogWindowProvider).window
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        if (android.os.Build.VERSION.SDK_INT >= 29) window.isStatusBarContrastEnforced = false
        WindowCompat.getInsetsController(window, view).isAppearanceLightStatusBars = false
    }
    LaunchedEffect(id, repository, offline, retry) {
        loading = true
        error = null
        try {
            if (article == null) article = repository.cachedArticle(id)
            if (offline) {
                if (article == null) error = "Новость ещё не сохранена для чтения без сети."
            } else {
                article = repository.article(id)
                unavailable = false
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (failure is NewsFailure.Http && failure.status in listOf(401, 403, 404)) {
                article = null
                unavailable = true
                if (failure.status != 404) onAccessLost()
            }
            error = newsError(failure)
        } finally {
            loading = false
        }
    }

    val current = article
    val cover = current?.cover ?: summary?.cover.takeIf { current == null && !unavailable }
    val title = current?.title ?: summary?.title.takeIf { current == null && !unavailable }
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        LazyColumn(
            Modifier.fillMaxSize().navigationBarsPadding(),
            contentPadding = PaddingValues(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (cover != null) item {
                Box {
                    NewsCoverImage(cover, repository, offline, ContentScale.Fit)
                    title?.let {
                        Box(
                            Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                                .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = .85f)))),
                            contentAlignment = Alignment.BottomCenter,
                        ) {
                            Text(
                                it, style = MaterialTheme.typography.headlineMedium, color = Color.White, fontWeight = FontWeight.Bold,
                                modifier = Modifier.widthIn(max = 760.dp).fillMaxWidth()
                                    .padding(horizontal = AppContentHorizontalPadding).padding(top = 32.dp, bottom = 16.dp),
                            )
                        }
                    }
                }
            }
            item {
                Box(Modifier.fillMaxWidth().then(if (cover == null) Modifier.statusBarsPadding().padding(top = 56.dp) else Modifier),
                    contentAlignment = Alignment.TopCenter) {
                    Column(Modifier.widthIn(max = 760.dp).fillMaxWidth().padding(horizontal = AppContentHorizontalPadding),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (cover == null) title?.let { Text(it, style = MaterialTheme.typography.headlineMedium) }
                        current?.let {
                            Text(newsDate(it.publishedAt), style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            SelectionContainer { AssistantRichText(it.text, linkifyPlainUrls = true) }
                        }
                        if (error != null) NewsStatus(error.orEmpty(), if (offline) null else { { retry++ } })
                        if (current == null && loading) CircularProgressIndicator()
                    }
                }
            }
        }
        Box(Modifier.fillMaxWidth()
            .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = .75f), Color.Transparent)))
            .statusBarsPadding().height(36.dp))
        IconButton(onClick = onBack, modifier = Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(end = 8.dp)) {
            Box(Modifier.size(38.dp).background(Color.Black.copy(alpha = .7f), CircleShape),
                contentAlignment = Alignment.Center) {
                Icon(Icons.Default.Close, contentDescription = "Закрыть статью", tint = Color.White)
            }
        }
    }
}

@Composable
private fun NewsCoverImage(cover: NewsCover, repository: NewsRepository, offline: Boolean, scale: ContentScale) {
    val bitmap by produceState<ImageBitmap?>(null, cover, repository, offline) {
        value = null
        try {
            val bytes = repository.cover(cover, offline)
            value = withContext(Dispatchers.Default) {
                bytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // An unavailable cover leaves a stable card and readable content.
        }
    }
    val ratio = if (scale == ContentScale.Crop) 16f / 9f else (cover.width.toFloat() / cover.height.coerceAtLeast(1)).coerceIn(0.5f, 3f)
    Box(Modifier.fillMaxWidth().aspectRatio(ratio).background(MaterialTheme.colorScheme.surfaceVariant)) {
        bitmap?.let { Image(it, contentDescription = null, contentScale = scale, modifier = Modifier.fillMaxSize()) }
    }
}

@Composable
private fun NewsStatus(message: String, retry: (() -> Unit)?) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(message, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (retry != null) TextButton(onClick = retry) { Text("Повторить") }
    }
}

private fun newsError(error: Exception) = (error as? NewsFailure)?.message ?: "Не удалось загрузить новости."

private fun newsDate(date: String): String =
    runCatching { DateTimeFormatter.ofPattern("d MMMM yyyy, HH:mm", Locale.forLanguageTag("ru"))
        .withZone(ZoneId.systemDefault()).format(Instant.parse(date)) }.getOrDefault("")
