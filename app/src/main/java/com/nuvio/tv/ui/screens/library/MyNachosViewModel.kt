package com.nuvio.tv.ui.screens.library

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nuvio.tv.core.poster.CustomPosterScreen
import com.nuvio.tv.core.poster.patternForScreen
import com.nuvio.tv.core.poster.withCustomPosterUrls
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.LayoutPreferenceDataStore
import com.nuvio.tv.data.local.WatchedSeriesStateHolder
import com.nuvio.tv.domain.model.LibraryEntry
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.domain.model.WatchedItem
import com.nuvio.tv.domain.repository.LibraryRepository
import com.nuvio.tv.domain.repository.WatchProgressRepository
import com.nuvio.tv.nachos.NachosGenres
import com.nuvio.tv.nachos.NachosMy
import com.nuvio.tv.nachos.NachosMyAnswer
import com.nuvio.tv.nachos.NachosStanding
import com.nuvio.tv.nachos.NachosStats
import com.nuvio.tv.nachos.NachosStatus
import com.nuvio.tv.nachos.NachosTasteProfile
import com.nuvio.tv.nachos.NachosIds
import com.nuvio.tv.nachos.NachosKids
import com.nuvio.tv.nachos.NachosMark
import com.nuvio.tv.nachos.NachosMyRules
import com.nuvio.tv.nachos.NachosRecommendations
import com.nuvio.tv.nachos.NachosTitleCards
import com.nuvio.tv.nachos.nachosAppLanguage
import com.nuvio.tv.ui.components.posteroptions.PosterOptionsController
import com.nuvio.tv.ui.screens.home.ContinueWatchingItem
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch

/** "My Nachos" of the profile that is in use now. */
@Immutable
data class MyNachosState(
    val profileId: Int = 0,
    val loading: Boolean = true,
    val continueWatching: List<ContinueWatchingItem> = emptyList(),
    val saved: List<MetaPreview> = emptyList(),
    val liked: List<MetaPreview> = emptyList(),
    val history: List<MetaPreview> = emptyList(),
    /** Where the profile stands with its titles, from the backend; empty until it answered once. */
    val standings: List<Pair<NachosStatus, List<MetaPreview>>> = emptyList(),
    val stats: NachosStats? = null,
    /** Genre and its strength; empty until the profile watched or marked enough. */
    val genres: List<Pair<String, Float>> = emptyList(),
    val taste: NachosTasteProfile? = null,
    val forYou: List<MetaPreview> = emptyList(),
    /** Saved from an add-on: that add-on, by "type:id". */
    val addons: Map<String, String> = emptyMap()
) {
    val empty: Boolean get() = !loading && continueWatching.isEmpty() && saved.isEmpty() && liked.isEmpty() && history.isEmpty() && standings.isEmpty()
}

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class MyNachosViewModel @Inject constructor(
    private val library: LibraryRepository,
    private val progress: WatchProgressRepository,
    private val recommendations: NachosRecommendations,
    private val cards: NachosTitleCards,
    private val my: NachosMy,
    private val kids: NachosKids,
    private val layout: LayoutPreferenceDataStore,
    private val watchedSeries: WatchedSeriesStateHolder,
    profiles: ProfileManager,
    val posterOptions: PosterOptionsController
) : ViewModel() {
    private class Source(val profile: Int, val saved: List<LibraryEntry>, val progress: List<WatchProgress>, val watched: List<WatchedItem>, val marks: List<NachosMark>)

    private val mutableForYou = MutableStateFlow<Pair<Int, List<MetaPreview>>>(0 to emptyList())

    /** The kept answer at once, then a new one: when the page opens and after something was watched, marked or saved. */
    @OptIn(FlowPreview::class)
    private fun answers(profile: Int): Flow<NachosMyAnswer?> = flow {
        emit(my.kept(profile))
        merge(progress.allProgress, progress.watchedItems, library.libraryItems, recommendations.changes).map { }
            .debounce(GATHER_MS).transformLatest { emitAll(my.fresh(profile, nachosAppLanguage())) }.collect { emit(it) }
    }

    /** Changes with the profile: nothing of one profile is ever shown under another. */
    val state: StateFlow<MyNachosState> = profiles.activeProfileId.flatMapLatest { profile ->
        flow {
            emit(MyNachosState(profile))
            // The library and the marks of [profile] only.
            val source: Flow<Source> = combine(
                library.libraryItems, progress.allProgress, progress.watchedItems, combine(recommendations.changes, NachosIds.version) { a, b -> a to b }.distinctUntilChanged()
            ) { saved, all, watched, _ -> Source(profile, saved, all, watched, recommendations.marks(profile)) }
            val shown = combine(source, answers(profile).distinctUntilChanged()) { from, answer -> from to answer }.transformLatest { (from, answer) ->
                val language = nachosAppLanguage()
                val history = NachosMyRules.history(from.watched, from.progress)
                val liked = NachosMyRules.liked(from.marks)
                val saved = from.saved.sortedByDescending { it.listedAt }
                val wanted = liked.take(PART) + saved.take(PART).mapNotNull { NachosIds.title(it.type, it.id) } +
                    history.take(PART).mapNotNull { NachosIds.title(it.rawType, it.id) } +
                    answer?.statuses?.values.orEmpty().flatMap { it.map(NachosStanding::title) }
                val first = cards.kept(wanted.distinct(), language)
                emit(build(from, answer, saved, liked, history, first))
                if (wanted.any { it !in first }) emit(build(from, answer, saved, liked, history, cards.of(wanted.distinct(), language)))
            }
            combine(shown, mutableForYou, layout.customPosterUrlPattern, layout.customPosterEnabledScreens) { s, forYou, pattern, screens ->
                val address = patternForScreen(pattern, CustomPosterScreen.LIBRARY, screens)
                s.copy(
                    saved = s.saved.withCustomPosterUrls(address), liked = s.liked.withCustomPosterUrls(address), history = s.history.withCustomPosterUrls(address),
                    forYou = if (s.genres.isNotEmpty() && forYou.first == profile) forYou.second.withCustomPosterUrls(address) else emptyList()
                )
            }.collect { emit(it) }
        }
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), MyNachosState(profiles.activeProfileId.value))

    val watchedMovieIds: StateFlow<Set<String>> = progress.observeWatchedMovieIds().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), emptySet())
    val watchedSeriesIds: StateFlow<Set<String>> = watchedSeries.fullyWatchedSeriesIds

    val posterSize: StateFlow<Pair<Int, Int>?> = combine(layout.posterCardWidthDp, layout.posterCardCornerRadiusDp) { w, r -> w to r }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    init {
        posterOptions.bind(viewModelScope)
        viewModelScope.launch {
            profiles.activeProfileId.flatMapLatest { profile -> state.map { it.genres.isNotEmpty() && it.profileId == profile }.distinctUntilChanged().map { profile to it } }
                .distinctUntilChanged().transformLatest { (profile, knows) ->
                    recommendations.refresh(profile)
                    if (knows) emit(profile to recommendations.forYou(kids.active.value, nachosAppLanguage()))
                }.collect { mutableForYou.value = it }
        }
    }

    private fun build(from: Source, answer: NachosMyAnswer?, saved: List<LibraryEntry>, liked: List<String>, history: List<MetaPreview>, cards: Map<String, MetaPreview>): MyNachosState {
        fun complete(item: MetaPreview) = NachosMyRules.complete(item, NachosIds.title(item.rawType, item.id)?.let(cards::get))
        val seen = history.map(::complete).filter { it.name.isNotBlank() }
        val hebrew = nachosAppLanguage() == "he"
        val local = seen.associateBy { NachosIds.title(it.rawType, it.id) }
        val standings = answer?.statuses.orEmpty().map { (status, titles) ->
            status to titles.mapNotNull { t -> (local[t.title] ?: cards[t.title])?.let { NachosMyRules.standing(it, t) } }
        }.filter { it.second.isNotEmpty() }
        val top = answer?.taste?.genres?.firstOrNull()?.second ?: 0f
        return MyNachosState(
            profileId = from.profile, loading = false,
            continueWatching = NachosMyRules.continueWatching(from.progress).filter { it.name.isNotBlank() }.map { p ->
                val card = NachosIds.title(p.contentType, p.contentId)?.let(cards::get)
                ContinueWatchingItem.InProgress(
                    if (card == null) p else p.copy(name = card.name, poster = p.poster ?: card.poster, backdrop = p.backdrop ?: card.background),
                    genres = card?.genres.orEmpty(), releaseInfo = card?.releaseInfo
                )
            },
            saved = saved.map { complete(it.toMetaPreview()) },
            liked = liked.mapNotNull(cards::get),
            history = seen,
            standings = standings,
            stats = answer?.stats?.takeIf { it.movies + it.episodes > 0 },
            // The backend's word, the same on every device; this TV's own count only while there is none.
            genres = when {
                answer != null -> answer.taste?.genres.orEmpty().mapNotNull { (id, share) -> NachosGenres.name(id, hebrew)?.let { it to if (top > 0) share / top else 0f } }
                NachosMyRules.knowsTaste(history, from.marks) -> NachosMyRules.genres(seen, from.marks, cards)
                else -> emptyList()
            },
            taste = answer?.taste,
            addons = saved.mapNotNull { entry -> entry.addonBaseUrl?.takeIf { it.isNotBlank() }?.let { "${entry.type}:${entry.id}" to it } }.toMap()
        )
    }

    fun removeFromContinueWatching(item: ContinueWatchingItem) {
        val p = (item as? ContinueWatchingItem.InProgress)?.progress ?: return
        viewModelScope.launch { progress.removeProgress(p.contentId, p.season, p.episode) }
    }

    fun markWatched(item: ContinueWatchingItem) {
        val p = (item as? ContinueWatchingItem.InProgress)?.progress ?: return
        viewModelScope.launch { progress.markAsCompleted(p) }
    }

    private companion object {
        /** Titles of one part that get their full card (the rest show what was saved with them). */
        const val PART = 40
        const val GATHER_MS = 1_500L
    }
}
