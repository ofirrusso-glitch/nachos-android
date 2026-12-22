package com.nuvio.tv.ui.screens.library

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
internal enum class MyPart { CONTINUE, SAVED, LIKED, HISTORY, TASTE }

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
        MyPart.SAVED -> LibraryScreen(savedOnly = true, onOpenDownloads = {}, onNavigateToDetail = onNavigateToDetail)
        MyPart.LIKED -> MyNachosList(stringResource(R.string.nachos_my_liked), state.liked, cardStyle, watched, open, options)
        MyPart.HISTORY -> MyNachosList(stringResource(R.string.nachos_my_history), state.history, cardStyle, watched, open, options)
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
        listOf(MyPart.SAVED to state.saved, MyPart.LIKED to state.liked, MyPart.HISTORY to state.history, MyPart.TASTE to state.forYou).filter { it.second.isNotEmpty() }
    }
    val first = if (state.continueWatching.isNotEmpty()) MyPart.CONTINUE else rows.firstOrNull()?.first
    val target = part?.takeIf { p -> p == first || rows.any { it.first == p } } ?: first
    fun focusIn(p: MyPart) = if (!placed && p == target) index else -1
    val focused = { p: MyPart, i: Int, back: String? -> placed = true; part = p; index = i; behind = back }

    Box(Modifier.fillMaxSize().background(NuvioTheme.colors.Background)) {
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
                contentPadding = PaddingValues(top = NuvioTheme.spacing.xl, bottom = NuvioTheme.spacing.xxxl),
                verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.xl)
            ) {
                if (state.continueWatching.isNotEmpty()) item(key = MyPart.CONTINUE) {
                    ContinueWatchingSection(
                        items = state.continueWatching, onItemClick = onContinue, onDetailsClick = onDetails, onRemoveItem = onRemove,
                        onStartFromBeginning = onStartFromBeginning, onMarkWatched = onMarkWatched, focusedItemIndex = focusIn(MyPart.CONTINUE),
                        onItemFocused = { i -> focused(MyPart.CONTINUE, i, (state.continueWatching.getOrNull(i) as? ContinueWatchingItem.InProgress)?.progress?.backdrop) }
                    )
                }
                rows.forEach { (p, items) ->
                    if (p == MyPart.TASTE) item(key = "genres") { MyNachosGenres(state.genres) }
                    item(key = p) {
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
                    }
                }
                // Enough to say something about the taste, while its suggestions are still on their way.
                if (state.genres.isNotEmpty() && state.forYou.isEmpty()) item(key = "genres") { MyNachosGenres(state.genres) }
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

/** The focused title's picture, far behind the rows; one picture, changed only once the focus rests. */
@Composable
private fun MyNachosBackdrop(address: String?) {
    var shown by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(address) { delay(350); shown = address }
    val context = LocalContext.current
    val base = NuvioTheme.colors.Background
    Box(Modifier.fillMaxWidth().fillMaxHeight(0.72f)) {
        shown?.let { picture ->
            AsyncImage(
                model = remember(picture) {
                    // (A quarter of the screen's points: it is dark and out of the way, and costs little.)
                    ImageRequest.Builder(context).data(picture.replace("/t/p/original/", "/t/p/w1280/").replace("/t/p/w1280/", "/t/p/w780/")).size(780, 440).crossfade(400).build()
                },
                contentDescription = null, contentScale = ContentScale.Crop, alpha = 0.5f, modifier = Modifier.fillMaxSize()
            )
        }
        Box(Modifier.fillMaxSize().background(remember(base) { Brush.verticalGradient(0f to base.copy(alpha = 0.55f), 0.35f to base.copy(alpha = 0.25f), 1f to base) }))
    }
}

/** What the profile tends to like: each genre as strong as it is. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun MyNachosGenres(genres: List<Pair<String, Float>>) {
    Column(Modifier.padding(horizontal = NuvioTheme.spacing.xxxl), verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md)) {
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
