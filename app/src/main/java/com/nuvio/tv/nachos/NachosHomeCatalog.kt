package com.nuvio.tv.nachos

import android.content.Context
import com.nuvio.tv.R
import com.nuvio.tv.data.remote.api.TmdbApi
import com.nuvio.tv.data.remote.api.TmdbDiscoverResult
import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.AddonResource
import com.nuvio.tv.domain.model.CatalogDescriptor
import com.nuvio.tv.domain.model.CatalogExtra
import com.nuvio.tv.domain.model.CatalogRow
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.LocalDate
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.sync.withPermit

/**
 * Nachos Home rows straight from TMDB, in the app's language (titles, descriptions and posters):
 * picked for you, trending, popular, new, top rated, Israeli, hidden gems and family. With a media
 * server connected, Home keeps only what's on it (see NachosAvailability), so every title plays.
 * A kids profile gets children's rows instead (TMDB's own age ratings and kids genres).
 *
 * Shown as a built-in catalog source, so it uses Home's normal loading, paging and caching.
 */
@Singleton
class NachosHomeCatalog @Inject constructor(
    @ApplicationContext private val context: Context,
    private val tmdbApi: TmdbApi,
    private val kids: NachosKids,
    private val availability: NachosAvailability,
    private val recommendations: NachosRecommendations,
    private val tmdbService: com.nuvio.tv.core.tmdb.TmdbService
) {
    /**
     * Titles by their IMDb id where TMDB knows it: BetterPosters, the media server and the other
     * sources all work by IMDb id. (Looked up only for what's left after the server check.)
     */
    private suspend fun withImdbIds(items: List<MetaPreview>): List<MetaPreview> = kotlinx.coroutines.coroutineScope {
        val gate = kotlinx.coroutines.sync.Semaphore(8)
        items.map { item ->
            async {
                val tmdb = item.id.removePrefix("tmdb:").toIntOrNull() ?: return@async item
                val imdb = runCatching { gate.withPermit { tmdbService.tmdbToImdb(tmdb, item.rawType) } }.getOrNull()
                if (imdb != null && imdb.startsWith("tt")) item.copy(id = imdb, imdbId = imdb) else item
            }
        }.awaitAll()
    }

    private data class Row(
        val id: String,
        val title: Int,
        val series: Boolean,
        val path: String,
        val params: Map<String, String> = emptyMap(),
        val kids: Boolean = false
    )

    private val today get() = LocalDate.now().toString()

    private fun rows(kidsProfile: Boolean): List<Row> = if (kidsProfile) listOf(
        Row(FOR_YOU, R.string.nachos_row_for_you, false, "", kids = true),
        Row("kids_movies", R.string.nachos_row_kids_movies, false, "discover/movie",
            mapOf("certification_country" to "US", "certification.lte" to "PG", "with_genres" to "10751", "sort_by" to "popularity.desc"), true),
        Row("kids_animation", R.string.nachos_row_kids_animation, false, "discover/movie",
            mapOf("certification_country" to "US", "certification.lte" to "PG", "with_genres" to "16", "sort_by" to "popularity.desc"), true),
        Row("kids_series", R.string.nachos_row_kids_series, true, "discover/tv",
            mapOf("with_genres" to "10762", "sort_by" to "popularity.desc"), true),
        Row("kids_family_series", R.string.nachos_row_family_series, true, "discover/tv",
            mapOf("with_genres" to "10751", "without_genres" to "80,18,10768", "sort_by" to "popularity.desc"), true)
    ) else listOf(
        Row(FOR_YOU, R.string.nachos_row_for_you, false, ""),
        Row("trending_movies", R.string.nachos_row_trending_movies, false, "trending/movie/day"),
        Row("trending_series", R.string.nachos_row_trending_series, true, "trending/tv/day"),
        Row("popular_movies", R.string.nachos_row_popular_movies, false, "movie/popular"),
        Row("popular_series", R.string.nachos_row_popular_series, true, "tv/popular"),
        Row("new_movies", R.string.nachos_row_new_movies, false, "discover/movie",
            mapOf("sort_by" to "primary_release_date.desc", "vote_count.gte" to "40")),
        Row("top_movies", R.string.nachos_row_top_movies, false, "movie/top_rated"),
        Row("top_series", R.string.nachos_row_top_series, true, "tv/top_rated"),
        Row("israeli_series", R.string.nachos_row_israeli, true, "discover/tv",
            mapOf("with_origin_country" to "IL", "sort_by" to "popularity.desc")),
        Row("hidden_gems", R.string.nachos_row_hidden_gems, false, "discover/movie",
            mapOf("vote_average.gte" to "7.3", "vote_count.gte" to "250", "vote_count.lte" to "2500", "sort_by" to "vote_average.desc")),
        Row("family_movies", R.string.nachos_row_family, false, "discover/movie",
            mapOf("with_genres" to "10751", "sort_by" to "popularity.desc"))
    )

    /** The built-in source (none without a TMDB key); changes when a kids profile comes or goes. */
    val addon: Flow<Addon?> = kids.active.map { kidsProfile ->
        if (NachosKeys.tmdb.isBlank()) return@map null
        Addon(
            id = ADDON_ID,
            name = "Nachos",
            displayName = "Nachos",
            version = if (kidsProfile) "kids" else "all",
            description = null,
            logo = null,
            baseUrl = BASE_URL,
            catalogs = rows(kidsProfile).map { row ->
                CatalogDescriptor(
                    type = if (row.series) ContentType.SERIES else ContentType.MOVIE,
                    id = row.id,
                    name = nachosLocalized(context).getString(row.title),
                    extra = listOf(CatalogExtra(name = "skip")),
                    pageSize = PAGES_PER_LOAD * 20,
                    showInHome = true,
                    hasExplicitShowInHome = true
                )
            },
            types = listOf(ContentType.MOVIE, ContentType.SERIES),
            resources = listOf(AddonResource(name = "catalog", types = emptyList(), idPrefixes = null))
        )
    }

    /** One load of a row: [PAGES_PER_LOAD] TMDB pages, already narrowed to what's on the server. */
    suspend fun catalog(catalogId: String, catalogName: String, skip: Int): CatalogRow = withContext(Dispatchers.IO) {
        val kidsProfile = kids.active.value
        val language = nachosAppLanguage()
        val row = rows(kidsProfile).firstOrNull { it.id == catalogId } ?: rows(!kidsProfile).first { it.id == catalogId }
        if (row.id == FOR_YOU) {
            val items = if (skip > 0) emptyList() else recommendations.forYou(kidsProfile, language)
            return@withContext result(row, catalogName, withImdbIds(availability.filterItems(items)), skip, hasMore = false)
        }
        val firstPage = skip / 20 + 1
        var totalPages = firstPage
        val items = ArrayList<MetaPreview>()
        for (page in firstPage until firstPage + PAGES_PER_LOAD) {
            if (page > totalPages && page > firstPage) break
            val params = HashMap(row.params)
            params["api_key"] = NachosKeys.tmdb
            params["language"] = language
            params["page"] = page.toString()
            params["include_adult"] = "false"
            if (row.id == "new_movies") params["primary_release_date.lte"] = today
            if (row.kids && row.series) params["include_null_first_air_dates"] = "false"
            val response = tmdbApi.nachosList(row.path, params).body() ?: break
            totalPages = (response.totalPages ?: page).coerceAtMost(MAX_PAGE)
            response.results.orEmpty().mapNotNullTo(items) { it.toPreview(row.series) }
            if (page >= totalPages) break
        }
        val unique = items.distinctBy { it.id }
        result(row, catalogName, withImdbIds(availability.filterItems(unique)), skip, hasMore = firstPage + PAGES_PER_LOAD - 1 < totalPages)
    }

    private fun result(row: Row, name: String, items: List<MetaPreview>, skip: Int, hasMore: Boolean): CatalogRow {
        val type = if (row.series) "series" else "movie"
        return CatalogRow(
            addonId = ADDON_ID,
            addonName = "Nachos",
            addonBaseUrl = BASE_URL,
            catalogId = row.id,
            catalogName = name,
            type = ContentType.fromString(type),
            rawType = type,
            items = items,
            isLoading = false,
            hasMore = hasMore,
            currentPage = skip / (PAGES_PER_LOAD * 20),
            supportsSkip = hasMore,
            skipStep = PAGES_PER_LOAD * 20
        )
    }

    private fun TmdbDiscoverResult.toPreview(series: Boolean): MetaPreview? {
        val title = (title ?: name ?: originalTitle ?: originalName)?.takeIf { it.isNotBlank() } ?: return null
        return MetaPreview(
            id = "tmdb:$id",
            type = if (series) ContentType.SERIES else ContentType.MOVIE,
            rawType = if (series) "series" else "movie",
            name = title,
            poster = posterPath?.let { "https://image.tmdb.org/t/p/w500$it" },
            posterShape = PosterShape.POSTER,
            background = backdropPath?.let { "https://image.tmdb.org/t/p/w1280$it" },
            logo = null,
            description = overview?.takeIf { it.isNotBlank() },
            releaseInfo = (if (series) firstAirDate else releaseDate)?.take(4),
            released = (if (series) firstAirDate else releaseDate)?.takeIf { it.isNotBlank() },
            imdbRating = voteAverage?.toFloat(),
            voteCount = voteCount,
            genres = emptyList()
        )
    }

    companion object {
        const val ADDON_ID = "nachos.home"
        const val BASE_URL = "nachos-home://tmdb"
        const val FOR_YOU = "for_you"
        private const val PAGES_PER_LOAD = 2
        private const val MAX_PAGE = 500
        fun isAddon(baseUrl: String?): Boolean = baseUrl == BASE_URL
    }
}
