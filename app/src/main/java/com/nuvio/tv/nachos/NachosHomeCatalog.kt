package com.nuvio.tv.nachos

import android.content.Context
import com.nuvio.tv.R
import com.nuvio.tv.data.mediaserver.ServerMediaKind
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
import kotlinx.coroutines.flow.flowOn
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
    private val recommendations: NachosRecommendations,
    private val matcher: com.nuvio.tv.data.mediaserver.ServerMatcher,
    private val profiles: com.nuvio.tv.core.profile.ProfileManager,
    private val serverRepository: dagger.Lazy<com.nuvio.tv.data.mediaserver.ServerRepository>,
    private val serverCatalog: dagger.Lazy<com.nuvio.tv.data.mediaserver.ServerCatalog>,
    private val titleCards: dagger.Lazy<NachosTitleCards>
) {
    private val store = NachosRowStore(java.io.File(context.filesDir, "nachos_rows"))
    private val extrasGate = kotlinx.coroutines.sync.Semaphore(8)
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
     * Titles by their IMDb id where it's known already (the media server's list has it, or it was looked
     * up before): BetterPosters, the media server and the other sources all work by it.
     */
    private fun withKnownIds(items: List<MetaPreview>): List<MetaPreview> {
        loadExtras()
        return items.map { item ->
            val tmdb = item.id.removePrefix("tmdb:").toIntOrNull() ?: return@map item
            val series = item.rawType == "series"
            val found = extras[(if (series) "tv" else "movie") + ":$tmdb"]
            val imdb = found?.first ?: matcher.knownImdb(if (series) ServerMediaKind.SERIES else ServerMediaKind.MOVIE, tmdb.toLong())
            if (imdb != null) NachosIds.learn(if (series) "series" else "movie", imdb, tmdb)
            item.copy(id = imdb ?: item.id, imdbId = imdb ?: item.imdbId, description = item.description?.takeIf { it.isNotBlank() } ?: found?.second)
        }
    }

    /**
     * What TMDB's list didn't have: an English description where there's no Hebrew one (the top of Home
     * always has text), the title's logo and the IMDb id. All of a row in one request to the Nachos server;
     * the row is on screen meanwhile, and its cards keep the names they were shown with.
     */
    private suspend fun completed(items: List<MetaPreview>): List<MetaPreview> = kotlinx.coroutines.coroutineScope {
        fun number(item: MetaPreview) = item.id.removePrefix("tmdb:").toIntOrNull() ?: item.imdbId?.let { NachosIds.title(item.rawType, it)?.substringAfterLast(':')?.toIntOrNull() }
        fun full(item: MetaPreview) = item.imdbId != null && !item.description.isNullOrBlank()
        fun title(item: MetaPreview) = (if (item.rawType == "series") "series" else "movie") + ":tmdb:" + number(item)
        val cards = titleCards.get().of(items.filter { !full(it) && number(it) != null }.map(::title), nachosAppLanguage())
        items.map { item ->
            val number = number(item)
            if (number == null || full(item)) return@map async { item }
            cards[title(item)]?.let { card ->
                return@map async { item.copy(imdbId = item.imdbId ?: card.imdbId, description = item.description?.takeIf { it.isNotBlank() } ?: card.description, logo = item.logo ?: card.logo) }
            }
            async {
                val kind = if (item.rawType == "series") "tv" else "movie"
                val key = "$kind:$number"
                val (imdb, overview) = extras[key] ?: extrasGate.withPermit { extras[key] ?: fetchExtras(kind, number) }.also {
                    // Only what was found is kept (a failed lookup is tried again next time).
                    if (it.first != null || it.second != null) { extras[key] = it; saveExtrasSoon() }
                }
                if (imdb != null) NachosIds.learn(item.rawType, imdb, number)
                item.copy(imdbId = imdb ?: item.imdbId, description = item.description?.takeIf { it.isNotBlank() } ?: overview)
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
        val maxPages: Int = MAX_PAGE,
        /** The owner's own name for the row (dashboard → Home), instead of [title]. */
        val label: String? = null,
        /** A row of what's newest on the media server(s). */
        val recent: Boolean = false,
        /** Titles picked by hand: (is a show, TMDB id), in order. */
        val picked: List<Pair<Boolean, Int>>? = null,
        /** Marked as a Top 10: its cards show their places. */
        val ranked: Boolean = false
    )

    /** Home's rows: the owner's published layout when there is one (not on kids profiles). */
    private fun rows(kidsProfile: Boolean): List<Row> {
        val layout = NachosKeys.homeLayout.value
        if (kidsProfile || layout == null) return builtInRows(kidsProfile)
        val builtIns = builtInRows(false).associateBy { it.id }
        val language = nachosAppLanguage()
        return layout.rows.mapNotNull { spec -> // (null: a built-in row this version doesn't know)
            val name = spec.titleIn(language)
            when (val c = spec.content) {
                is NachosHomeLayout.Content.Builtin -> builtIns[c.id]?.copy(label = name)
                is NachosHomeLayout.Content.Tmdb -> Row(spec.id, R.string.nachos_row_for_you, c.series, c.path, c.params,
                    maxPages = if (c.path.startsWith("trending")) 5 else MAX_PAGE, label = name ?: spec.key)
                is NachosHomeLayout.Content.Recent -> Row(spec.id, R.string.nachos_row_for_you, c.series, "", label = name ?: spec.key, recent = true)
                is NachosHomeLayout.Content.Custom -> Row(spec.id, R.string.nachos_row_for_you, spec.series, "", label = name ?: spec.key, picked = c.items)
            }?.copy(ranked = spec.ranked)
        }.distinctBy { it.id }
    }

    private fun Row.name(): String = label ?: nachosLocalized(context).getString(title)

    private val today get() = LocalDate.now().toString()

    private fun builtInRows(kidsProfile: Boolean): List<Row> = if (kidsProfile) listOf(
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
        Row("in_theaters", R.string.nachos_row_in_theaters, false, "movie/now_playing"),
        Row("on_the_air", R.string.nachos_row_on_the_air, true, "tv/on_the_air"),
        Row("latest_digital", R.string.nachos_row_latest_digital, false, "discover/movie",
            mapOf("with_release_type" to "4", "sort_by" to "primary_release_date.desc", "vote_count.gte" to "10")),
        Row("top_movies", R.string.nachos_row_top_movies, false, "movie/top_rated"),
        Row("top_series", R.string.nachos_row_top_series, true, "tv/top_rated"),
        Row("hidden_gems", R.string.nachos_row_hidden_gems, false, "discover/movie",
            mapOf("vote_average.gte" to "7.3", "vote_count.gte" to "250", "vote_count.lte" to "2500", "sort_by" to "vote_average.desc"))
    )

    /** The built-in source (none without a TMDB key); changes when a kids profile comes or goes. */
    val addon: Flow<Addon?> = kotlinx.coroutines.flow.combine(kids.active, NachosKeys.homeLayout, com.nuvio.tv.LocaleCache.changes) { kidsProfile, layout, _ -> kidsProfile to layout }.map { (kidsProfile, layout) ->
        if (NachosKeys.tmdb.isBlank()) return@map null
        Addon(
            id = ADDON_ID,
            name = "Nachos",
            displayName = "Nachos",
            // (The language too: the rows' names and titles come in it.)
            version = (if (kidsProfile) "kids" else "all:${layout?.version.orEmpty()}") + ":" + nachosAppLanguage(),
            description = null,
            logo = null,
            baseUrl = BASE_URL,
            catalogs = rows(kidsProfile).map { row ->
                CatalogDescriptor(
                    type = if (row.series) ContentType.SERIES else ContentType.MOVIE,
                    id = row.id,
                    name = row.name(),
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

    /**
     * One load of a row, already narrowed to what's on the server: first as it was last time (nothing is
     * asked for), then as it is now, and again when missing descriptions were found. Nothing is sent
     * twice when it didn't change, and a row younger than [FRESH_MS] isn't asked for again.
     */
    fun load(catalogId: String, catalogName: String, skip: Int): Flow<CatalogRow> = kotlinx.coroutines.flow.flow {
        val kidsProfile = kids.active.value
        val row = rows(kidsProfile).firstOrNull { it.id == catalogId } ?: rows(!kidsProfile).firstOrNull { it.id == catalogId }
            ?: builtInRows(false).firstOrNull { it.id == catalogId }
        if (row == null) {
            emit(result(Row(catalogId, R.string.nachos_row_for_you, false, ""), catalogName, emptyList(), skip, hasMore = false))
            return@flow
        }
        val personal = row.id == FOR_YOU || row.id == BECAUSE
        val key = if (skip > 0) null else listOf(
            row.id, row.path, row.params.toSortedMap(), row.picked, row.recent, row.series, nachosAppLanguage(), kidsProfile,
            if (personal) profiles.activeProfileId.value else 0,
            if (row.recent) serverRepository.get().enabledConnections().joinToString { c -> c.id + c.selectedLibraries.map { it.id } } else ""
        ).joinToString("|")
        var shown: CatalogRow? = null
        suspend fun show(content: NachosRowContent, last: Boolean) {
            val items = if (row.recent) content.items else withKnownIds(availability.filterItems(if (row.picked != null) kids.filterForKids(content.items) else content.items))
            val next = result(row, content.name ?: catalogName, items, skip, content.hasMore)
            if (next.items.isEmpty() && !last || next == shown) return
            shown = next
            emit(next)
        }

        val kept = key?.let(store::read)
        val fresh = kept != null && !personal && System.currentTimeMillis() - kept.at < (if (row.recent) FRESH_RECENT_MS else FRESH_MS)
        if (kept != null) show(kept, last = fresh)
        if (!fresh) {
            val content = fetch(row, catalogName, skip, kidsProfile) { first -> if (kept == null) show(first, last = false) }
            if (content != null) {
                if (key != null && content.items.isNotEmpty()) store.write(key, content)
                show(content, last = true)
            } else if (shown == null) show(NachosRowContent(emptyList(), false, 0L), last = true)
        }
        val now = shown ?: return@flow
        if (row.recent || now.items.isEmpty()) return@flow
        val complete = now.copy(items = completed(now.items))
        if (complete != now) emit(complete)
    }.flowOn(Dispatchers.IO)

    /** The row's titles from where they come; null when that can't be reached. [first]: the first page, as soon as it's there. */
    private suspend fun fetch(row: Row, catalogName: String, skip: Int, kidsProfile: Boolean, first: suspend (NachosRowContent) -> Unit): NachosRowContent? {
        val language = nachosAppLanguage()
        val now = System.currentTimeMillis()
        if (row.recent) return recentRow(row, catalogName, skip)?.let { NachosRowContent(it.items, it.hasMore, now) }
        row.picked?.let { picked -> return NachosRowContent(if (skip > 0) emptyList() else pickedTitles(picked, language), false, now) }
        if (row.id == BECAUSE) {
            val found = if (skip > 0) null else recommendations.becauseYouWatched(language)
            return NachosRowContent(found?.second.orEmpty(), false, now, found?.first?.let { nachosLocalized(context).getString(R.string.nachos_row_because, it) })
        }
        if (row.id == FOR_YOU) return NachosRowContent(if (skip > 0) emptyList() else recommendations.forYou(kidsProfile, language), false, now)

        val firstPage = skip / 20 + 1
        suspend fun page(page: Int): com.nuvio.tv.data.remote.api.TmdbDiscoverResponse? {
            val params = HashMap(row.params)
            params["api_key"] = NachosKeys.tmdb
            params["language"] = language
            params["page"] = page.toString()
            params["include_adult"] = "false"
            if (row.params["sort_by"] == "primary_release_date.desc") params["primary_release_date.lte"] = today
            if (row.kids && row.series) params["include_null_first_air_dates"] = "false"
            return try {
                tmdbApi.nachosList(row.path, params).body()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
        }
        // The first page says how many there are, and is shown at once; the rest of this load is read
        // at the same time. Several pages per load, because only what's on the server stays in the row.
        val opening = page(firstPage) ?: return null
        val totalPages = (opening.totalPages ?: firstPage).coerceAtMost(row.maxPages)
        val hasMore = firstPage + PAGES_PER_LOAD - 1 < totalPages
        val items = opening.results.orEmpty().mapNotNullTo(ArrayList()) { it.toPreview(row.series) }
        return kotlinx.coroutines.coroutineScope {
            val rest = (firstPage + 1 until firstPage + PAGES_PER_LOAD).filter { it <= totalPages }.map { p -> async { page(p) } }
            first(NachosRowContent(items.distinctBy { it.id }, hasMore, now))
            val pages = rest.awaitAll()
            pages.forEach { r -> r?.results.orEmpty().mapNotNullTo(items) { it.toPreview(row.series) } }
            // A page that didn't come: shown as it is, but asked for again next time.
            NachosRowContent(items.distinctBy { it.id }, hasMore, if (pages.any { it == null }) 0L else now)
        }
    }

    private suspend fun pickedTitles(picked: List<Pair<Boolean, Int>>, language: String): List<MetaPreview> {
        val wanted = picked.map { (series, id) -> "${if (series) "series" else "movie"}:tmdb:$id" }
        val cards = titleCards.get().of(wanted, language)
        return wanted.mapNotNull(cards::get)
    }

    /** Newest on the media server(s): each library's own newest-first list, taken in turns. */
    private suspend fun recentRow(row: Row, name: String, skip: Int): CatalogRow? {
        val kind = if (row.series) com.nuvio.tv.data.mediaserver.ServerMediaKind.SERIES else com.nuvio.tv.data.mediaserver.ServerMediaKind.MOVIE
        val lists = serverRepository.get().enabledConnections().flatMap { connection ->
            connection.selectedLibraries(kind).map { library -> connection to library }
        }.map { (connection, library) ->
            runCatching {
                serverCatalog.get().catalog(
                    addonBaseUrl = com.nuvio.tv.data.mediaserver.ServerCatalog.baseUrl(connection.id),
                    addonId = com.nuvio.tv.data.mediaserver.ServerCatalog.addonId(connection.id),
                    addonName = "Nachos",
                    catalogId = library.id,
                    catalogName = library.name,
                    type = kind.contentType,
                    skip = skip,
                    extraArgs = emptyMap()
                )
            }.getOrNull()
        }.filterNotNull()
        if (lists.isEmpty()) return null
        val merged = ArrayList<MetaPreview>()
        val longest = lists.maxOfOrNull { it.items.size } ?: 0
        for (i in 0 until longest) lists.forEach { l -> l.items.getOrNull(i)?.let(merged::add) }
        return result(row, name, kids.filterForKids(merged.distinctBy { it.id }), skip, hasMore = lists.any { it.hasMore })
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
            skipStep = PAGES_PER_LOAD * 20,
            ranked = row.ranked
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
            genres = NachosGenres.names(genreIds, nachosAppLanguage() == "he")
        )
    }

    companion object {
        const val ADDON_ID = "nachos.home"
        const val BASE_URL = "nachos-home://tmdb"
        const val FOR_YOU = "for_you"
        const val BECAUSE = "because_you_watched"
        private const val PAGES_PER_LOAD = 4
        private const val MAX_PAGE = 500
        private const val FRESH_MS = 20 * 60_000L
        private const val FRESH_RECENT_MS = 3 * 60_000L
        fun isAddon(baseUrl: String?): Boolean = baseUrl == BASE_URL
    }
}
