package com.nuvio.tv.ui.screens.library

import androidx.compose.foundation.focusable
import androidx.compose.runtime.key
import androidx.compose.ui.focus.onFocusChanged
import com.nuvio.tv.nachos.NachosStatus
import com.nuvio.tv.nachos.NachosTasteProfile
import kotlin.math.roundToInt
import com.nuvio.tv.NachosFeatures
import com.nuvio.tv.nachos.LocalNachosPageTop
import com.nuvio.tv.nachos.NachosTopBarSpace
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import com.nuvio.tv.nachos.nachosPage
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.nuvio.tv.R
import com.nuvio.tv.domain.model.CatalogRow
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.nachos.nachosPosterCard
import com.nuvio.tv.ui.components.CatalogRowSection
import com.nuvio.tv.ui.components.ContinueWatchingSection
import com.nuvio.tv.ui.components.EmptyScreenState
import com.nuvio.tv.ui.components.GridContentCard
import com.nuvio.tv.ui.components.LoadingIndicator
import com.nuvio.tv.ui.components.PosterCardDefaults
import com.nuvio.tv.ui.components.PosterCardStyle
import com.nuvio.tv.ui.components.posteroptions.PosterOptionsHost
import com.nuvio.tv.ui.screens.home.ContinueWatchingItem
import com.nuvio.tv.ui.screens.home.HeroBackdropState
import com.nuvio.tv.ui.theme.NuvioTheme
import kotlinx.coroutines.delay

/** The parts of the page, in their order. */
internal enum class MyPart { CONTINUE, STATUS, SAVED, LIKED, HISTORY, TASTE }

private const val ROW = 20

/**
 * "My Nachos": what the profile in use is in the middle of, saved, liked and watched, and what it tends
 * to like. A part with nothing in it isn't there. "See all" opens a part's whole list in place.
 */
@Composable
fun MyNachosScreen(
    viewModel: MyNachosViewModel = hiltViewModel(),
    onNavigateToDetail: (String, String, String?) -> Unit,
    onContinue: (ContinueWatchingItem) -> Unit,
    onOpenDetails: (ContinueWatchingItem) -> Unit,
    onStartFromBeginning: (ContinueWatchingItem) -> Unit
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val movies by viewModel.watchedMovieIds.collectAsStateWithLifecycle()
    val shows by viewModel.watchedSeriesIds.collectAsStateWithLifecycle()
    val size by viewModel.posterSize.collectAsStateWithLifecycle()
    val cardStyle = (size?.let { (w, r) -> PosterCardDefaults.Style.copy(width = w.dp, height = (w * 3 / 2).dp, cornerRadius = r.dp) } ?: PosterCardDefaults.Style).nachosPosterCard()
    var all by rememberSaveable { mutableStateOf<MyPart?>(null) }

    BackHandler(enabled = all != null) { all = null }
    val open = { item: MetaPreview ->
        HeroBackdropState.update(item.background)
        onNavigateToDetail(item.id, item.apiType, state.addons["${item.apiType}:${item.id}"])
    }
    val watched = { item: MetaPreview -> item.id in if (item.apiType == "series") shows else movies }
    val options = { item: MetaPreview -> viewModel.posterOptions.show(item, state.addons["${item.apiType}:${item.id}"].orEmpty()) }

    when (all) {
        // The saved titles keep their lists, filters and order.
        MyPart.SAVED -> BelowTheBar { LibraryScreen(savedOnly = true, onOpenDownloads = {}, onNavigateToDetail = onNavigateToDetail) }
        MyPart.LIKED -> BelowTheBar { MyNachosList(stringResource(R.string.nachos_my_liked), state.liked, cardStyle, watched, open, options) }
        MyPart.HISTORY -> BelowTheBar { MyNachosList(stringResource(R.string.nachos_my_history), state.history, cardStyle, watched, open, options) }
        else -> MyNachosParts(state, cardStyle, watched, open, options, { all = it }, onContinue, onOpenDetails, onStartFromBeginning,
            viewModel::removeFromContinueWatching, viewModel::markWatched)
    }

    val optionsState by viewModel.posterOptions.state.collectAsStateWithLifecycle()
    PosterOptionsHost(
        state = optionsState, controller = viewModel.posterOptions,
        onNavigateToDetail = { id, type, addon -> onNavigateToDetail(id, type, addon.takeIf { it.isNotBlank() }) }
    )
}

@Composable
internal fun MyNachosParts(
    state: MyNachosState,
    cardStyle: PosterCardStyle,
    watched: (MetaPreview) -> Boolean,
    onOpen: (MetaPreview) -> Unit,
    onOptions: (MetaPreview) -> Unit,
    onAll: (MyPart) -> Unit,
    onContinue: (ContinueWatchingItem) -> Unit,
    onDetails: (ContinueWatchingItem) -> Unit,
    onStartFromBeginning: (ContinueWatchingItem) -> Unit,
    onRemove: (ContinueWatchingItem) -> Unit,
    onMarkWatched: (ContinueWatchingItem) -> Unit
) {
    var behind by remember { mutableStateOf<String?>(null) }
    // Where the person was, for coming back from a title; the first card when the page is new.
    var part by rememberSaveable(state.profileId) { mutableStateOf<MyPart?>(null) }
    var index by rememberSaveable(state.profileId) { mutableIntStateOf(0) }
    var placed by remember(state.profileId) { mutableStateOf(false) }
    val list = rememberLazyListState()

    val rows = remember(state) {
        listOf(MyPart.STATUS to state.standings.firstOrNull()?.second.orEmpty(), MyPart.SAVED to state.saved, MyPart.LIKED to state.liked, MyPart.HISTORY to state.history, MyPart.TASTE to state.forYou).filter { it.second.isNotEmpty() }
    }
    val first = if (state.continueWatching.isNotEmpty()) MyPart.CONTINUE else rows.firstOrNull()?.first
    val target = part?.takeIf { p -> p == first || rows.any { it.first == p } } ?: first
    fun focusIn(p: MyPart) = if (!placed && p == target) index else -1
    val focused = { p: MyPart, i: Int, back: String? -> placed = true; part = p; index = i; behind = back }

    // The menu floats over this page: its background is one piece from the top of the screen down.
    val above = if (NachosFeatures.TOP_NAV) NachosTopBarSpace else 0.dp
    Box(Modifier.fillMaxSize().nachosPage()) {
        MyNachosBackdrop(behind)
        com.nuvio.tv.nachos.NachosArtworkGlow(address = { behind }, hidden = { false })
        when {
            state.loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { LoadingIndicator() }
            state.empty -> EmptyScreenState(
                title = stringResource(R.string.nachos_my_empty_title), subtitle = stringResource(R.string.nachos_my_empty_text),
                icon = Icons.Default.BookmarkBorder, modifier = Modifier.align(Alignment.Center)
            )
            else -> LazyColumn(
                state = list, modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(top = above + NuvioTheme.spacing.xl, bottom = NuvioTheme.spacing.xxxl),
                verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.xl)
            ) {
                if (state.continueWatching.isNotEmpty()) item(key = MyPart.CONTINUE) { Box(Modifier.fadesUnder(list, MyPart.CONTINUE, above)) {
                    ContinueWatchingSection(
                        items = state.continueWatching, onItemClick = onContinue, onDetailsClick = onDetails, onRemoveItem = onRemove,
                        onStartFromBeginning = onStartFromBeginning, onMarkWatched = onMarkWatched, focusedItemIndex = focusIn(MyPart.CONTINUE),
                        onItemFocused = { i -> focused(MyPart.CONTINUE, i, (state.continueWatching.getOrNull(i) as? ContinueWatchingItem.InProgress)?.progress?.backdrop) }
                    )
                } }
                rows.forEach { (p, items) ->
                    if (p == MyPart.STATUS) {
                        item(key = p) { Box(Modifier.fadesUnder(list, p, above)) {
                            MyNachosStatus(state, cardStyle, focusIn(p), watched, onOpen, onOptions) { i, back -> focused(p, i, back) }
                        } }
                        return@forEach
                    }
                    if (p == MyPart.TASTE) item(key = "genres") { Box(Modifier.fadesUnder(list, "genres", above)) { MyNachosGenres(state.genres, state.taste) } }
                    item(key = p) { Box(Modifier.fadesUnder(list, p, above)) {
                        val title = stringResource(when (p) {
                            MyPart.SAVED -> R.string.nachos_my_saved
                            MyPart.LIKED -> R.string.nachos_my_liked
                            MyPart.TASTE -> R.string.nachos_my_for_you
                            else -> R.string.nachos_my_history
                        })
                        val row = remember(items, title) {
                            CatalogRow(
                                addonId = "nachos-my", addonName = "", addonBaseUrl = "", catalogId = p.name.lowercase(), catalogName = title,
                                type = items.first().type, items = items.take(ROW), hasMore = false
                            )
                        }
                        CatalogRowSection(
                            catalogRow = row, posterCardStyle = cardStyle, showAddonName = false, showCatalogTypeSuffix = false,
                            showSeeAll = p != MyPart.TASTE && items.size > ROW, onSeeAll = { onAll(p) },
                            onItemClick = { id, type, _ -> items.firstOrNull { it.id == id && it.apiType == type }?.let(onOpen) },
                            onItemLongPress = { item, _ -> onOptions(item) }, isItemWatched = watched,
                            focusedItemIndex = focusIn(p).coerceAtMost(row.items.lastIndex),
                            onItemFocused = { i -> focused(p, i, row.items.getOrNull(i)?.background) }
                        )
                    } }
                }
                // Enough to say something about the taste, while its suggestions are still on their way.
                if (state.genres.isNotEmpty() && state.forYou.isEmpty()) item(key = "genres") { MyNachosGenres(state.genres, state.taste) }
            }
        }
    }
    LaunchedEffect(target, state.loading) {
        // Back from a title far down the page: its row has to be on the screen before it can take the focus.
        if (placed || state.loading || target == null || target == first) return@LaunchedEffect
        val place = (if (state.continueWatching.isNotEmpty()) 1 else 0) + rows.indexOfFirst { it.first == target } + if (target == MyPart.TASTE) 1 else 0
        withFrameNanos { }
        runCatching { list.scrollToItem(place) }
    }
}

/** A part's whole list, which starts under the menu, on the same background as behind the menu. */
@Composable
private fun BelowTheBar(content: @Composable () -> Unit) {
    val above = if (NachosFeatures.TOP_NAV) NachosTopBarSpace else 0.dp
    Box(Modifier.fillMaxSize().nachosPage().padding(top = above)) {
        CompositionLocalProvider(LocalNachosPageTop provides above, content = content)
    }
}

/** A row that has gone up behind the menu fades out with it, so the menu's words stay readable. */
private fun Modifier.fadesUnder(list: LazyListState, key: Any, above: Dp): Modifier = graphicsLayer {
    compositingStrategy = CompositingStrategy.ModulateAlpha
    val row = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key } ?: return@graphicsLayer
    val hidden = above.toPx() - (row.offset - list.layoutInfo.viewportStartOffset)
    alpha = (1f - hidden / FADE.toPx()).coerceIn(0f, 1f)
}

private val FADE = 72.dp
/** How far down the focused title's picture goes. */
private const val PICTURE = 0.72f

/** The focused title's picture, far behind the rows; one picture, changed only once the focus rests. */
@Composable
private fun MyNachosBackdrop(address: String?) {
    var shown by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(address) { delay(350); shown = address }
    val context = LocalContext.current
    val base = NuvioTheme.colors.Background
    Box(Modifier.fillMaxSize()) {
        shown?.let { picture ->
            AsyncImage(
                model = remember(picture) {
                    // (A quarter of the screen's points: it is dark and out of the way, and costs little.)
                    ImageRequest.Builder(context).data(picture.replace("/t/p/original/", "/t/p/w1280/").replace("/t/p/w1280/", "/t/p/w780/")).size(780, 440).crossfade(400).build()
                },
                contentDescription = null, contentScale = ContentScale.Crop, alpha = 0.5f, modifier = Modifier.fillMaxWidth().fillMaxHeight(PICTURE)
            )
            // (To the end of the screen: stopping with the picture left a line across the page.)
            Box(Modifier.fillMaxSize().background(remember(base) { Brush.verticalGradient(0f to base.copy(alpha = 0.55f), 0.35f * PICTURE to base.copy(alpha = 0.25f), PICTURE to base, 1f to base) }))
        }
    }
}

/** What the profile tends to like: each genre as strong as it is. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun MyNachosGenres(genres: List<Pair<String, Float>>, taste: NachosTasteProfile? = null) {
    // One stop for the remote: at the end of the page nothing else would bring this onto the screen.
    var focused by remember { mutableStateOf(false) }
    val frame = RoundedCornerShape(18.dp)
    Column(
        Modifier.padding(horizontal = NuvioTheme.spacing.xxxl - 14.dp).onFocusChanged { focused = it.isFocused }.focusable()
            .border(2.dp, if (focused) Color.White.copy(alpha = 0.85f) else Color.Transparent, frame).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md)) {
        Text(stringResource(R.string.nachos_my_taste), style = MaterialTheme.typography.headlineMedium, color = NuvioTheme.colors.TextPrimary)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md)) {
            val shape = RoundedCornerShape(14.dp)
            genres.forEach { (genre, strength) ->
                Column(
                    Modifier.weight(1f).clip(shape).background(Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.11f), Color.White.copy(alpha = 0.05f))))
                        .border(1.dp, Color.White.copy(alpha = 0.10f), shape).padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(genre, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = NuvioTheme.colors.TextPrimary, maxLines = 1)
                    Box(Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)).background(Color.White.copy(alpha = 0.14f))) {
                        Box(Modifier.fillMaxWidth(strength.coerceIn(0.06f, 1f)).fillMaxHeight().background(Color.White.copy(alpha = 0.85f)))
                    }
                }
            }
        }
        if (taste != null) MyNachosTasteLine(taste)
    }
}

/** What else can honestly be said about the taste, in one line. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun MyNachosTasteLine(taste: NachosTasteProfile) {
    val movies = taste.movies
    val parts = listOfNotNull(
        movies?.let {
            when {
                it >= 0.6f -> stringResource(R.string.nachos_taste_mostly_movies, (it * 100).roundToInt())
                it <= 0.4f -> stringResource(R.string.nachos_taste_mostly_shows, 100 - (it * 100).roundToInt())
                else -> stringResource(R.string.nachos_taste_both)
            }
        },
        taste.decades.firstOrNull()?.takeIf { it.second >= 0.4f }?.let { stringResource(R.string.nachos_taste_decade, it.first) },
        taste.rating?.let { stringResource(R.string.nachos_taste_rating, String.format(java.util.Locale.US, "%.1f", it)) },
        taste.people.take(3).takeIf { it.isNotEmpty() }?.let { people -> stringResource(R.string.nachos_taste_people, people.joinToString(", ") { it.name }) }
    )
    Text(parts.joinToString("   ·   "), style = MaterialTheme.typography.bodyLarge, color = NuvioTheme.colors.TextPrimary)
    Text(stringResource(R.string.nachos_taste_from, taste.titles), style = MaterialTheme.typography.bodySmall, color = NuvioTheme.colors.TextTertiary)
}

/** Where the profile stands: how much it watched, and its titles by status; the status in focus shows its row. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun MyNachosStatus(
    state: MyNachosState,
    cardStyle: PosterCardStyle,
    focusedIndex: Int,
    watched: (MetaPreview) -> Boolean,
    onOpen: (MetaPreview) -> Unit,
    onOptions: (MetaPreview) -> Unit,
    onFocused: (Int, String?) -> Unit
) {
    var wanted by rememberSaveable(state.profileId) { mutableStateOf<NachosStatus?>(null) }
    val (status, items) = state.standings.firstOrNull { it.first == wanted } ?: state.standings.firstOrNull() ?: return
    Column(verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md)) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = NuvioTheme.spacing.xxxl), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md)
        ) {
            Text(stringResource(R.string.nachos_my_status), style = MaterialTheme.typography.headlineMedium, color = NuvioTheme.colors.TextPrimary)
            state.stats?.let { s ->
                Text(
                    listOfNotNull(
                        s.movies.takeIf { it > 0 }?.let { "$it ${stringResource(R.string.nachos_stat_movies)}" },
                        s.episodes.takeIf { it > 0 }?.let { "$it ${stringResource(R.string.nachos_stat_episodes)}" },
                        s.hours.takeIf { it > 0 }?.let { "$it ${stringResource(R.string.nachos_stat_hours)}" },
                        s.days30.takeIf { it > 0 }?.let { "$it ${stringResource(R.string.nachos_stat_days)}" }
                    ).joinToString("  ·  "),
                    style = MaterialTheme.typography.bodyMedium, color = NuvioTheme.colors.TextSecondary, maxLines = 1
                )
            }
        }
        Row(Modifier.padding(horizontal = NuvioTheme.spacing.xxxl), horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm)) {
            state.standings.forEach { (s, all) ->
                MyNachosStatusChip(stringResource(s.label), all.size, s == status) { wanted = s; onFocused(0, null) }
            }
        }
        val title = stringResource(status.label)
        val row = remember(items, title) {
            CatalogRow(
                addonId = "nachos-my", addonName = "", addonBaseUrl = "", catalogId = "status-${status.key}", catalogName = "",
                type = items.first().type, items = items, hasMore = false
            )
        }
        key(status) {
            CatalogRowSection(
                catalogRow = row, posterCardStyle = cardStyle, showAddonName = false, showCatalogTypeSuffix = false, showSeeAll = false, onSeeAll = {},
                onItemClick = { id, type, _ -> items.firstOrNull { it.id == id && it.apiType == type }?.let(onOpen) },
                onItemLongPress = { item, _ -> onOptions(item) }, isItemWatched = watched,
                focusedItemIndex = focusedIndex.coerceAtMost(items.lastIndex),
                onItemFocused = { i -> onFocused(i, items.getOrNull(i)?.background) }
            )
        }
    }
}

private val NachosStatus.label: Int
    get() = when (this) {
        NachosStatus.WATCHING -> R.string.nachos_status_watching
        NachosStatus.COMPLETED -> R.string.nachos_status_completed
        NachosStatus.PAUSED -> R.string.nachos_status_paused
        NachosStatus.PLANNED -> R.string.nachos_status_planned
    }

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun MyNachosStatusChip(label: String, count: Int, selected: Boolean, onFocused: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(50)
    Row(
        Modifier.onFocusChanged { if (it.isFocused && !focused) onFocused(); focused = it.isFocused }.focusable().clip(shape)
            .background(if (focused) Color.White else Color.White.copy(alpha = if (selected) 0.22f else 0.08f)).padding(horizontal = 16.dp, vertical = 7.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, style = MaterialTheme.typography.labelLarge, color = if (focused) Color.Black else Color.White, maxLines = 1)
        Text("$count", style = MaterialTheme.typography.labelLarge, color = (if (focused) Color.Black else Color.White).copy(alpha = 0.6f), maxLines = 1)
    }
}

/** One part's whole list. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun MyNachosList(
    title: String,
    items: List<MetaPreview>,
    cardStyle: PosterCardStyle,
    watched: (MetaPreview) -> Boolean,
    onOpen: (MetaPreview) -> Unit,
    onOptions: (MetaPreview) -> Unit
) {
    var at by rememberSaveable { mutableIntStateOf(0) }
    var placed by remember { mutableStateOf(false) }
    val grid = rememberLazyGridState()
    val target = remember { FocusRequester() }
    LaunchedEffect(items.isNotEmpty()) {
        if (placed || items.isEmpty()) return@LaunchedEffect
        if (at > 0) runCatching { grid.scrollToItem(at + 1) }
        repeat(10) {
            withFrameNanos { }
            if (!placed) runCatching { target.requestFocus() }
        }
    }
    LazyVerticalGrid(
        columns = GridCells.Adaptive(cardStyle.width), state = grid, modifier = Modifier.fillMaxSize().nachosPage(),
        contentPadding = PaddingValues(horizontal = NuvioTheme.spacing.xxxl, vertical = NuvioTheme.spacing.xl),
        horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md), verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.lg)
    ) {
        item(span = { GridItemSpan(maxLineSpan) }) {
            Text(title, style = MaterialTheme.typography.headlineMedium, color = NuvioTheme.colors.TextPrimary, fontWeight = FontWeight.SemiBold)
        }
        itemsIndexed(items, key = { _, item -> "${item.apiType}:${item.id}" }) { i, item ->
            GridContentCard(
                item = item, posterCardStyle = cardStyle, isWatched = watched(item), showLabel = true,
                focusRequester = if (i == at.coerceAtMost(items.lastIndex)) target else null,
                onFocused = { placed = true; at = i }, onClick = { onOpen(item) }, onLongPress = { onOptions(item) }
            )
        }
    }
}
