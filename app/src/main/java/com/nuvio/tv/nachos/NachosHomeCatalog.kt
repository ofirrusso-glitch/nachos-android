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
import kotlinx.coroutines.launch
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
    private val recommendations: NachosRecommendations
) {
    private val extras = java.util.concurrent.ConcurrentHashMap<String, Pair<String?, String?>>()
    private val extrasFile by lazy { java.io.File(context.filesDir, "nachos_home_extras.json") }
    @Volatile private var extrasLoaded = false
    private var extrasSave: kotlinx.coroutines.Job? = null
    private val extrasScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)

    /** IMDb ids and descriptions found before are kept on disk: Home opens without asking TMDB again. */
    private fun loadExtras() {
        if (extrasLoaded) return
        synchronized(extras) {
            if (extrasLoaded) return
            runCatching {
                if (extrasFile.exists()) {
                    val json = org.json.JSONObject(extrasFile.readText())
                    json.keys().forEach { k ->
                        val a = json.getJSONArray(k)
                        extras[k] = a.optString(0).ifEmpty { null } to a.optString(1).ifEmpty { null }
                    }
                }
            }
            extrasLoaded = true
        }
    }

    private fun saveExtrasSoon() {
        extrasSave?.cancel()
        extrasSave = extrasScope.launch {
            kotlinx.coroutines.delay(4_000L)
            val json = org.json.JSONObject()
            extras.entries.toList().takeLast(4000).forEach { (k, v) -> json.put(k, org.json.JSONArray().put(v.first.orEmpty()).put(v.second.orEmpty())) }
            runCatching {
                val tmp = java.io.File(extrasFile.path + ".tmp")
                tmp.writeText(json.toString())
                tmp.renameTo(extrasFile)
            }
        }
    }

    /**
     * Titles by their IMDb id where TMDB knows it (BetterPosters / PostersPlus, the media server and
     * the other sources all work by IMDb id), and an English description when TMDB has no Hebrew
     * one, so the top of Home always has text. One small request per title left after the server
     * check, remembered for the rest of the app run.
     */
    private suspend fun withImdbIds(items: List<MetaPreview>): List<MetaPreview> = kotlinx.coroutines.coroutineScope {
        loadExtras()
        val gate = kotlinx.coroutines.sync.Semaphore(8)
        items.map { item ->
            async {
                val tmdb = item.id.removePrefix("tmdb:").toIntOrNull() ?: return@async item
                val kind = if (item.rawType == "series") "tv" else "movie"
                val key = "$kind:$tmdb"
                val (imdb, overview) = extras[key] ?: gate.withPermit { fetchExtras(kind, tmdb) }.also {
                    // Only what was found is kept (a failed lookup is tried again next time).
                    if (it.first != null || it.second != null) {
                        extras[key] = it
                        saveExtrasSoon()
                    }
                }
                item.copy(
                    id = imdb ?: item.id,
                    imdbId = imdb ?: item.imdbId,
                    description = item.description?.takeIf { it.isNotBlank() } ?: overview
                )
            }
        }.awaitAll()
    }

    private fun fetchExtras(kind: String, tmdb: Int): Pair<String?, String?> = runCatching {
        val url = java.net.URL("https://api.themoviedb.org/3/$kind/$tmdb?api_key=${java.net.URLEncoder.encode(NachosKeys.tmdb, "UTF-8")}&language=en-US&append_to_response=external_ids")
        val c = url.openConnection() as java.net.HttpURLConnection
        try {
            c.connectTimeout = 6_000
            c.readTimeout = 8_000
            if (c.responseCode != 200) return@runCatching null to null
            val json = org.json.JSONObject(c.inputStream.bufferedReader().use { it.readText() })
            val imdb = (json.optString("imdb_id").takeIf { it.startsWith("tt") }
                ?: json.optJSONObject("external_ids")?.optString("imdb_id")?.takeIf { it.startsWith("tt") })
            imdb to json.optString("overview").takeIf { it.isNotBlank() }
        } finally {
            c.disconnect()
        }
    }.getOrElse { null to null }

    private data class Row(
        val id: String,
        val title: Int,
        val series: Boolean,
        val path: String,
        val params: Map<String, String> = emptyMap(),
        val kids: Boolean = false,
        /** At most this many TMDB pages (Top 100 = 5 pages of 20). */
        val maxPages: Int = MAX_PAGE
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
        Row(BECAUSE, R.string.nachos_row_because_short, false, ""),
        Row("top100_movies", R.string.nachos_row_top100_movies, false, "trending/movie/day", maxPages = 5),
        Row("top100_series", R.string.nachos_row_top100_series, true, "trending/tv/day", maxPages = 5),
        Row("trending_movies", R.string.nachos_row_trending_movies, false, "trending/movie/week"),
        Row("trending_series", R.string.nachos_row_trending_series, true, "trending/tv/week"),
        Row("in_theaters", R.string.nachos_row_in_theaters, false, "movie/now_playing"),
        Row("on_the_air", R.string.nachos_row_on_the_air, true, "tv/on_the_air"),
        Row("latest_digital", R.string.nachos_row_latest_digital, false, "discover/movie",
            mapOf("with_release_type" to "4", "sort_by" to "primary_release_date.desc", "vote_count.gte" to "10")),
        Row("israeli_series", R.string.nachos_row_israeli, true, "discover/tv",
            mapOf("with_origin_country" to "IL", "sort_by" to "popularity.desc")),
        Row("top_movies", R.string.nachos_row_top_movies, false, "movie/top_rated"),
        Row("top_series", R.string.nachos_row_top_series, true, "tv/top_rated"),
        Row("hidden_gems", R.string.nachos_row_hidden_gems, false, "discover/movie",
            mapOf("vote_average.gte" to "7.3", "vote_count.gte" to "250", "vote_count.lte" to "2500", "sort_by" to "vote_average.desc"))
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
        if (row.id == BECAUSE) {
            val found = if (skip > 0) null else recommendations.becauseYouWatched(language)
            val name = found?.first?.let { nachosLocalized(context).getString(R.string.nachos_row_because, it) } ?: catalogName
            return@withContext result(row, name, withImdbIds(availability.filterItems(found?.second.orEmpty())), skip, hasMore = false)
        }
        if (row.id == FOR_YOU) {
            val items = if (skip > 0) emptyList() else recommendations.forYou(kidsProfile, language)
            return@withContext result(row, catalogName, withImdbIds(availability.filterItems(items)), skip, hasMore = false)
        }
        val firstPage = skip / 20 + 1
        var totalPages = firstPage
        val items = ArrayList<MetaPreview>()
        suspend fun page(page: Int): com.nuvio.tv.data.remote.api.TmdbDiscoverResponse? {
            val params = HashMap(row.params)
            params["api_key"] = NachosKeys.tmdb
            params["language"] = language
            params["page"] = page.toString()
            params["include_adult"] = "false"
            if (row.params["sort_by"] == "primary_release_date.desc") params["primary_release_date.lte"] = today
            if (row.kids && row.series) params["include_null_first_air_dates"] = "false"
            return runCatching { tmdbApi.nachosList(row.path, params).body() }.getOrNull()
        }
        // The first page says how many there are; the rest of this load is read at the same time.
        // Several pages per load, because only what's on the server stays in the row.
        val first = page(firstPage)
        if (first != null) {
            totalPages = (first.totalPages ?: firstPage).coerceAtMost(row.maxPages)
            first.results.orEmpty().mapNotNullTo(items) { it.toPreview(row.series) }
            val rest = (firstPage + 1 until firstPage + PAGES_PER_LOAD).filter { it <= totalPages }
            kotlinx.coroutines.coroutineScope {
                rest.map { p -> async { page(p) } }.map { it.await() }
            }.forEach { r -> r?.results.orEmpty().mapNotNullTo(items) { it.toPreview(row.series) } }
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
        const val BECAUSE = "because_you_watched"
        private const val PAGES_PER_LOAD = 4
        private const val MAX_PAGE = 500
        fun isAddon(baseUrl: String?): Boolean = baseUrl == BASE_URL
    }
}
