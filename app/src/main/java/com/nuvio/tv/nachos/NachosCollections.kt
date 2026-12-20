package com.nuvio.tv.nachos

import android.content.Context
import android.util.Log
import com.nuvio.tv.R
import com.nuvio.tv.core.tmdb.TmdbCollectionSourceResolver
import com.nuvio.tv.data.local.CollectionsDataStore
import com.nuvio.tv.domain.model.Collection
import com.nuvio.tv.domain.model.CollectionFolder
import com.nuvio.tv.domain.model.CollectionSource
import com.nuvio.tv.domain.model.FolderViewMode
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.model.TmdbCollectionFilters
import com.nuvio.tv.domain.model.TmdbCollectionMediaType
import com.nuvio.tv.domain.model.TmdbCollectionSort
import com.nuvio.tv.domain.model.TmdbCollectionSource
import com.nuvio.tv.domain.model.TmdbCollectionSourceType
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Nachos collections on Home: streaming services, genres, decades and awards. Each card opens
 * TMDB's titles for it in the app's language, narrowed to what's on the media server (see
 * TmdbCollectionSourceResolver). Added once per profile; a profile that removes one keeps it removed.
 *
 * TMDB numbers used: watch-provider ids (movies, US catalogue) and network ids (shows) of each
 * service, and TMDB's genre ids. Award cards use TMDB keywords found by name when they're added.
 */
@Singleton
class NachosCollections @Inject constructor(
    @ApplicationContext private val context: Context,
    private val store: CollectionsDataStore,
    private val resolver: TmdbCollectionSourceResolver,
    private val tmdbApi: com.nuvio.tv.data.remote.api.TmdbApi
) {
    private val prefs = context.getSharedPreferences("nachos_collections", Context.MODE_PRIVATE)
    private val lock = Mutex()
    /** Pictures already on a card, so two cards never share one. */
    private val usedArt = HashSet<String>()

    private fun s(id: Int) = context.getString(id)

    private data class Service(val name: String, val tint: Long, val providerId: Int, val networkIds: List<Int>)

    private val services = listOf(
        Service("Netflix", 0xFFE50914, 8, listOf(213)),
        Service("Disney+", 0xFF113CCF, 337, listOf(2739)),
        Service("Apple TV+", 0xFF8E8E93, 350, listOf(2552)),
        Service("Prime Video", 0xFF00A8E1, 9, listOf(1024)),
        Service("HBO Max", 0xFF5822B4, 1899, listOf(49, 3186)),
        Service("Hulu", 0xFF1CE783, 15, listOf(453)),
        Service("Paramount+", 0xFF0064FF, 531, listOf(4330)),
        Service("Peacock", 0xFFF5B400, 386, listOf(3353))
    )

    /** Movie genre id, show genre id (null: films only). */
    private data class Genre(val title: Int, val tint: Long, val movie: Int, val tv: Int?)

    private val genres = listOf(
        Genre(R.string.nachos_genre_action, 0xFFE4572E, 28, 10759),
        Genre(R.string.nachos_genre_comedy, 0xFFF2B134, 35, 35),
        Genre(R.string.nachos_genre_drama, 0xFF6C5CE7, 18, 18),
        Genre(R.string.nachos_genre_thriller, 0xFF2D3436, 53, null),
        Genre(R.string.nachos_genre_scifi, 0xFF00B4D8, 878, 10765),
        Genre(R.string.nachos_genre_horror, 0xFF8B0000, 27, null),
        Genre(R.string.nachos_genre_romance, 0xFFE84393, 10749, null),
        Genre(R.string.nachos_genre_crime, 0xFF636E72, 80, 80),
        Genre(R.string.nachos_genre_animation, 0xFF00B894, 16, 16),
        Genre(R.string.nachos_genre_documentary, 0xFF0984E3, 99, 99),
        Genre(R.string.nachos_genre_family, 0xFFFD79A8, 10751, 10751),
        Genre(R.string.nachos_genre_fantasy, 0xFFA29BFE, 14, 10765),
        Genre(R.string.nachos_genre_war, 0xFF556B2F, 10752, 10768),
        Genre(R.string.nachos_genre_mystery, 0xFF34495E, 9648, 9648)
    )

    /** Adds the Nachos collections to the active profile once. Runs again harmlessly. */
    suspend fun ensure(profileId: Int) = lock.withLock {
        if (NachosKeys.tmdb.isBlank()) return@withLock
        val flag = "seeded_v2_p$profileId"
        if (prefs.getBoolean(flag, false)) return@withLock
        val current = runCatching { store.getCurrentCollections() }.getOrNull() ?: return@withLock
        if (current.any { it.id.startsWith(ID_PREFIX) }) {
            prefs.edit().putBoolean(flag, true).apply()
            return@withLock
        }
        usedArt.clear()
        val awards = runCatching { awardsCollection() }.getOrNull()
        val mine = listOfNotNull(servicesCollection(), genresCollection(), decadesCollection(), awards)
        runCatching { store.setCollections(current + mine) }
            .onSuccess { prefs.edit().putBoolean(flag, true).apply() }
            .onFailure { Log.w(TAG, "Collections not added: ${it.javaClass.simpleName}") }
    }

    private fun discover(
        title: String,
        media: TmdbCollectionMediaType,
        filters: TmdbCollectionFilters,
        sort: TmdbCollectionSort = TmdbCollectionSort.POPULAR_DESC
    ) = TmdbCollectionSource(TmdbCollectionSourceType.DISCOVER, title, null, media, sort.value, filters)

    private fun folder(id: String, title: String, tint: Long, sources: List<CollectionSource>, art: String? = null) = CollectionFolder(
        id = "$ID_PREFIX$id",
        title = title,
        tileShape = PosterShape.LANDSCAPE,
        textCardTint = tint,
        // The card's artwork (and the picture at the top while the card is highlighted).
        heroBackdropUrl = art,
        sources = sources
    )

    /** A wide picture for a card: the backdrop of the most popular well-known film that fits. */
    private suspend fun art(params: Map<String, String>, skip: Set<String>): String? = runCatching {
        tmdbApi.nachosList("discover/movie", params + mapOf(
            "api_key" to NachosKeys.tmdb, "sort_by" to "popularity.desc", "vote_count.gte" to "800", "include_adult" to "false"
        )).body()?.results.orEmpty()
            .mapNotNull { it.backdropPath }
            .firstOrNull { it !in skip }
    }.getOrNull()?.also { (skip as? MutableSet<String>)?.add(it) }?.let { "https://image.tmdb.org/t/p/w780$it" }

    private fun collection(id: String, title: Int, folders: List<CollectionFolder>) = Collection(
        id = "$ID_PREFIX$id",
        title = s(title),
        viewMode = FolderViewMode.TABBED_GRID,
        showAllTab = true,
        folders = folders
    )

    private fun servicesCollection(): Collection {
        val folders = services.map { svc ->
            val shows = svc.networkIds.map { net ->
                TmdbCollectionSource(TmdbCollectionSourceType.NETWORK, svc.name, net, TmdbCollectionMediaType.TV)
            }
            val films = discover(svc.name, TmdbCollectionMediaType.MOVIE,
                TmdbCollectionFilters(withWatchProviders = svc.providerId.toString(), watchRegion = "US"))
            folder("svc_${svc.providerId}", svc.name, svc.tint, shows + films)
        } + folder("svc_israel", s(R.string.nachos_collection_israeli), 0xFF0038B8, listOf(
            discover(s(R.string.nachos_collection_israeli), TmdbCollectionMediaType.TV, TmdbCollectionFilters(withOriginCountry = "IL")),
            discover(s(R.string.nachos_collection_israeli), TmdbCollectionMediaType.MOVIE, TmdbCollectionFilters(withOriginCountry = "IL"))
        ))
        return collection("services", R.string.nachos_collection_services, folders)
    }

    private suspend fun genresCollection(): Collection = collection("genres", R.string.nachos_collection_genres, genres.map { g ->
        val title = s(g.title)
        folder("genre_${g.movie}", title, g.tint, art = art(mapOf("with_genres" to g.movie.toString()), usedArt), sources = listOfNotNull(
            discover(title, TmdbCollectionMediaType.MOVIE, TmdbCollectionFilters(withGenres = g.movie.toString(), voteCountGte = 50)),
            g.tv?.let { discover(title, TmdbCollectionMediaType.TV, TmdbCollectionFilters(withGenres = it.toString(), voteCountGte = 20)) }
        ))
    })

    private suspend fun decadesCollection(): Collection {
        val decades = listOf(2020 to 0xFF6C5CE7, 2010 to 0xFF0984E3, 2000 to 0xFF00B894, 1990 to 0xFFE17055, 1980 to 0xFFD63031)
        val folders = decades.map { (start, tint) ->
            val title = context.getString(R.string.nachos_decade, start)
            val f = TmdbCollectionFilters(releaseDateGte = "$start-01-01", releaseDateLte = "${start + 9}-12-31", voteCountGte = 100)
            folder("decade_$start", title, tint, art = art(mapOf("primary_release_date.gte" to "$start-01-01", "primary_release_date.lte" to "${start + 9}-12-31"), usedArt), sources = listOf(
                discover(title, TmdbCollectionMediaType.MOVIE, f, TmdbCollectionSort.VOTE_COUNT_DESC),
                discover(title, TmdbCollectionMediaType.TV, f.copy(voteCountGte = 50), TmdbCollectionSort.VOTE_COUNT_DESC)
            ))
        } + folder("decade_classics", s(R.string.nachos_classics), 0xFF8D6E63, art = art(mapOf("primary_release_date.lte" to "1975-12-31"), usedArt), sources = listOf(
            discover(s(R.string.nachos_classics), TmdbCollectionMediaType.MOVIE,
                TmdbCollectionFilters(releaseDateLte = "1979-12-31", voteCountGte = 300), TmdbCollectionSort.VOTE_AVERAGE_DESC)
        ))
        return collection("decades", R.string.nachos_collection_decades, folders)
    }

    /**
     * Awards: TMDB keywords whose names match each award (looked up by name now, so no numbers are
     * guessed), plus "Critically acclaimed" from TMDB's ratings. Awards with no matching keyword are left out.
     */
    private suspend fun awardsCollection(): Collection {
        data class Award(val id: String, val title: Int, val tint: Long, val queries: List<String>, val mustHave: List<String>)
        val awards = listOf(
            Award("oscar", R.string.nachos_award_oscar, 0xFFC9A227, listOf("oscar", "academy award"), listOf("oscar", "academy award")),
            Award("globe", R.string.nachos_award_globe, 0xFFB8860B, listOf("golden globe"), listOf("golden globe")),
            Award("cannes", R.string.nachos_award_cannes, 0xFF9C7A3C, listOf("palme d'or", "cannes"), listOf("palme", "cannes")),
            Award("emmy", R.string.nachos_award_emmy, 0xFFB08D57, listOf("emmy"), listOf("emmy"))
        )
        val folders = awards.mapNotNull { a ->
            val ids = a.queries.flatMap { q -> runCatching { resolver.searchKeywords(q) }.getOrDefault(emptyMap()).entries }
                .filter { (_, name) -> a.mustHave.any { name.contains(it, ignoreCase = true) } &&
                    (name.contains("win", true) || name.contains("best", true) || name.contains("award", true) || name.contains("palme", true)) }
                .map { it.key }.distinct().take(6)
            if (ids.isEmpty()) return@mapNotNull null
            val title = s(a.title)
            val f = TmdbCollectionFilters(withKeywords = ids.joinToString("|"))
            folder("award_${a.id}", title, a.tint, art = art(mapOf("with_keywords" to ids.joinToString("|")), usedArt), sources = listOf(
                discover(title, TmdbCollectionMediaType.MOVIE, f, TmdbCollectionSort.VOTE_COUNT_DESC),
                discover(title, TmdbCollectionMediaType.TV, f, TmdbCollectionSort.VOTE_COUNT_DESC)
            ))
        } + folder("award_acclaimed", s(R.string.nachos_award_acclaimed), 0xFF2E86DE, art = art(mapOf("vote_average.gte" to "8.2"), usedArt), sources = listOf(
            discover(s(R.string.nachos_award_acclaimed), TmdbCollectionMediaType.MOVIE,
                TmdbCollectionFilters(voteAverageGte = 8.0, voteCountGte = 3000), TmdbCollectionSort.VOTE_AVERAGE_DESC),
            discover(s(R.string.nachos_award_acclaimed), TmdbCollectionMediaType.TV,
                TmdbCollectionFilters(voteAverageGte = 8.2, voteCountGte = 1000), TmdbCollectionSort.VOTE_AVERAGE_DESC)
        ))
        return collection("awards", R.string.nachos_collection_awards, folders)
    }

    companion object {
        private const val TAG = "NachosCollections"
        const val ID_PREFIX = "nachos-"
    }
}
