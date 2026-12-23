package com.nuvio.tv.nachos

import android.content.Context
import com.nuvio.tv.R
import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.data.mediaserver.ServerConnection
import com.nuvio.tv.data.mediaserver.ServerIndexEntry
import com.nuvio.tv.data.mediaserver.ServerItemRef
import com.nuvio.tv.data.mediaserver.ServerMatcher
import com.nuvio.tv.data.mediaserver.ServerMediaKind
import com.nuvio.tv.data.mediaserver.ServerRepository
import com.nuvio.tv.data.mediaserver.ServerTitle
import com.nuvio.tv.data.remote.api.TmdbApi
import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.AddonResource
import com.nuvio.tv.domain.model.CatalogDescriptor
import com.nuvio.tv.domain.model.CatalogExtra
import com.nuvio.tv.domain.model.CatalogRow
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Searching the media servers, one search for all of their libraries, by the rules every Nachos app
 * shares ([NachosSearchRules]).
 *
 * The server's own search looks for the exact letters in the one name each title has there, so
 * "הכוכב הבא" found nothing when the server calls it "The Next Star". TMDB says which titles a name
 * belongs to, and the server's own list decides what is there. That list used to be asked for with a
 * few seconds' patience, and what came later was dropped without a word; now what is known is shown at
 * once, and the rest is put in its place whenever it arrives.
 */
@Singleton
class NachosServerSearch @Inject constructor(
    @ApplicationContext private val context: Context,
    private val matcher: ServerMatcher,
    private val repository: ServerRepository,
    private val tmdbApi: TmdbApi,
    private val tmdb: TmdbService,
    private val claims: NachosClaims,
    private val tvdb: NachosTvdb
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val titles = ConcurrentHashMap<String, ServerTitle>()

    private class Answer(val movies: List<MetaPreview>, val shows: List<MetaPreview>, val showsFirst: Boolean, val complete: Boolean)
    private class Run(val query: String, val revision: Int, val startedAt: Long) {
        val answer = MutableStateFlow<Answer?>(null)
        var job: Job? = null
    }
    @Volatile private var last: Run? = null

    /** What the search page searches: one source with a row of movies and a row of shows. */
    fun addon(): Addon = Addon(
        id = ADDON_ID, name = "Nachos", displayName = "Nachos", version = "1", description = null, logo = null, baseUrl = BASE_URL,
        catalogs = listOf(ServerMediaKind.MOVIE to R.string.type_movies, ServerMediaKind.SERIES to R.string.type_series_plural).map { (kind, name) ->
            CatalogDescriptor(
                type = ContentType.fromString(kind.contentType), rawType = kind.contentType, id = "search." + kind.contentType,
                name = nachosLocalized(context).getString(name), extra = listOf(CatalogExtra(name = "search", isRequired = true))
            )
        },
        types = listOf(ContentType.MOVIE, ContentType.SERIES),
        resources = listOf(AddonResource(name = "catalog", types = emptyList(), idPrefixes = null))
    )

    /** For the search that was asked last: do its shows fit better than its movies? */
    fun showsFirst(query: String): Boolean = last?.takeIf { it.query == query.trim() }?.answer?.value?.showsFirst == true

    /** One row of the search, again each time more is known; ends when nothing more is coming. */
    fun rows(type: String, catalogId: String, catalogName: String, query: String): Flow<CatalogRow> {
        val series = ServerMediaKind.fromContentType(type) == ServerMediaKind.SERIES
        return run(query.trim()).answer.filterNotNull()
            .transformWhile { emit(it); !it.complete }
            .map { answer -> (if (series) answer.shows else answer.movies) to answer.complete }
            .distinctUntilChanged()
            .map { (items, _) ->
                CatalogRow(
                    addonId = ADDON_ID, addonName = "Nachos", addonBaseUrl = BASE_URL, catalogId = catalogId, catalogName = catalogName,
                    type = ContentType.fromString(type), rawType = type, items = items, isLoading = false, hasMore = false, currentPage = 0,
                    supportsSkip = false, skipStep = 0, extraArgs = mapOf("search" to query)
                )
            }
    }

    @Synchronized
    private fun run(query: String): Run {
        val now = System.currentTimeMillis()
        val revision = repository.uiState.value.revision
        last?.let { if (it.query == query && it.revision == revision && now - it.startedAt < KEEP_MS) return it }
        last?.job?.cancel()
        val run = Run(query, revision, now)
        run.job = scope.launch { search(run) }
        last = run
        return run
    }

    private class Item(val connection: ServerConnection, val entry: ServerIndexEntry, val kind: ServerMediaKind) {
        val key: String = ServerItemRef(connection.id, entry.itemId).encode()
    }

    private data class Known(val library: List<Item>?, val hits: List<NachosSearchRules.Hit>?, val own: List<ServerTitle>?, val complete: Boolean)

    private suspend fun search(run: Run) = coroutineScope {
        if (titles.size > 3_000) titles.clear()
        val connections = repository.enabledConnections()
        val library = MutableStateFlow<List<Item>?>(null)
        val hits = MutableStateFlow<List<NachosSearchRules.Hit>?>(null)
        val own = MutableStateFlow<List<ServerTitle>?>(null)
        val hitsDone = MutableStateFlow(false)
        launch { library.value = connections.map { c -> async { everything(c) } }.awaitAll().flatten() }
        launch {
            // TheTVDB knows Israeli titles by names TMDB doesn't have.
            val israeli = async { withTimeoutOrNull(TMDB_WAIT_MS) { tvdb.search(run.query) }.orEmpty() }
            val fromTmdb = withTimeoutOrNull(TMDB_WAIT_MS) { tmdbHits(run.query) }.orEmpty()
            hits.value = fromTmdb
            val answer = NachosTvdb.join(fromTmdb, israeli.await())
            hits.value = answer
            // Titles the server knows only by IMDb: the first answers' IMDb ids tell which they are.
            val onlyImdb = library.filterNotNull().first().any { it.entry.ids.tmdb == null && it.entry.ids.imdb != null }
            if (onlyImdb) hits.value = answer.mapIndexed { i, hit ->
                async { if (i >= IMDB_AT_MOST || hit.imdb != null) hit else hit.copy(imdb = withTimeoutOrNull(TMDB_WAIT_MS) { tmdb.tmdbToImdb(hit.tmdb.toInt(), if (hit.series) "series" else "movie") }) }
            }.awaitAll()
            hitsDone.value = true
        }
        launch { own.value = withTimeoutOrNull(OWN_WAIT_MS) { connections.map { c -> async { serversOwn(c, run.query) } }.awaitAll().flatten() }.orEmpty() }
        combine(library, hits, own, hitsDone) { l, h, o, done -> Known(l, h, o, l != null && h != null && o != null && done) }.transformWhile { all ->
            emit(all)
            !all.complete
        }.collect { (l, h, o, complete) ->
            if (l == null && o == null) return@collect
            val answer = answer(run.query, l.orEmpty(), h.orEmpty(), o.orEmpty(), complete)
            if (complete) scope.launch { correct(l.orEmpty(), h.orEmpty()) }
            // An empty row in the middle would show "nothing found" for a moment.
            if (complete || answer.movies.isNotEmpty() || answer.shows.isNotEmpty()) run.answer.value = answer
        }
    }

    /**
     * Titles in the results that carry another title's number: once TMDB confirms that the number is
     * another's, the right one is remembered, and the result opens the right page.
     */
    private suspend fun correct(library: List<Item>, hits: List<NachosSearchRules.Hit>) {
        val items = library.filter { it.entry.year != null && (it.entry.ids.tmdb != null || it.entry.ids.imdb != null) }.associateBy { it.key }
        val suspects = NachosSearchRules.mislabelled(items.values.map { title(it.key, it.kind == ServerMediaKind.SERIES, it.entry.names, it.entry.ids.tmdb, it.entry.ids.imdb, it.entry.year) }, hits)
        for ((title, hit) in suspects.take(8)) {
            val item = items.getValue(title.key)
            if (!claims.isWrong(item.kind, item.entry.ids, item.entry.year)) continue
            NachosWrongIds.learn(item.kind, item.entry.ids, item.entry.year!!, hit.tmdb)
            titles.remove(title.key)
            last = null // the next look at these results reads them with the right number
        }
    }

    private suspend fun answer(query: String, library: List<Item>, hits: List<NachosSearchRules.Hit>, own: List<ServerTitle>, complete: Boolean): Answer {
        val items = LinkedHashMap<String, NachosSearchRules.Title>()
        library.forEach { item ->
            items[item.key] = title(item.key, item.kind == ServerMediaKind.SERIES, item.entry.names, item.entry.ids.tmdb, item.entry.ids.imdb, item.entry.year)
        }
        own.forEach { t ->
            titles[t.preview.id] = t
            items.getOrPut(t.preview.id) {
                title(t.preview.id, t.preview.apiType == "series", listOf(t.preview.name), t.externalIds.tmdb, t.externalIds.imdb, t.preview.releaseInfo?.take(4)?.toIntOrNull())
            }
        }
        val seen = HashSet<String>()
        val found = NachosSearchRules.order(query, items.values.toList(), hits, own.mapTo(HashSet()) { it.preview.id })
            // The same title in two libraries is one result.
            .filter { f -> f.title.tmdb?.let { seen.add("${f.title.series}:$it") } ?: true }
        val (shows, movies) = found.partition { it.title.series }
        val wanted = (movies.take(NachosSearchRules.SECTION) + shows.take(NachosSearchRules.SECTION)).map { it.title.key }
        load(wanted)
        fun row(list: List<NachosSearchRules.Found>) = list.take(NachosSearchRules.SECTION).mapNotNull { titles[it.title.key]?.preview }
        return Answer(row(movies), row(shows), NachosSearchRules.showsFirst(found), complete)
    }

    private fun title(key: String, series: Boolean, names: List<String>, tmdb: Long?, imdb: String?, year: Int?) = NachosSearchRules.Title(
        key, series, names,
        tmdb ?: imdb?.let { NachosIds.title(if (series) "series" else "movie", it)?.substringAfterLast(':')?.toLongOrNull() }, imdb, year
    )

    /** Pictures and texts of the results, all of a server's in one request. */
    private suspend fun load(keys: List<String>) = coroutineScope {
        val missing = keys.filterNot(titles::containsKey).mapNotNull(ServerItemRef::parse).groupBy { it.connectionId }
        missing.flatMap { (connection, refs) -> refs.chunked(60).map { connection to it } }.map { (connection, refs) ->
            async {
                try {
                    repository.call(connection) { provider, session -> provider.titles(session, refs.map { it.itemId }) }
                        .forEach { titles[it.preview.id] = it }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.w("NachosSearch", "Titles not loaded: ${e.javaClass.simpleName}")
                }
            }
        }.awaitAll()
        Unit
    }

    private suspend fun everything(connection: ServerConnection): List<Item> =
        listOf(ServerMediaKind.MOVIE, ServerMediaKind.SERIES).flatMap { kind ->
            matcher.titlesWhere(connection, kind) { true }.map { Item(connection, it, it.kind ?: kind) }
        }.distinctBy { it.key }

    private suspend fun serversOwn(connection: ServerConnection, query: String): List<ServerTitle> = coroutineScope {
        listOf(ServerMediaKind.MOVIE, ServerMediaKind.SERIES).map { kind ->
            async {
                try {
                    val libraries = connection.selectedLibraries(kind)
                    if (libraries.isEmpty()) emptyList()
                    else repository.call(connection.id) { provider, session -> provider.search(session, kind, libraries, query, NachosSearchRules.SECTION) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    emptyList()
                }
            }
        }.awaitAll().flatten()
    }

    /** TMDB's search knows a title's names in every language, and its other names. */
    private suspend fun tmdbHits(query: String): List<NachosSearchRules.Hit> = coroutineScope {
        listOf(false, true).map { series ->
            async {
                val (hebrew, english) = listOf("he-IL", "en-US").map { language -> async { tmdbPage(query, series, language) } }.awaitAll()
                val names = (hebrew + english).groupBy { it.id }
                (hebrew + english).distinctBy { it.id }.map { first ->
                    val all = names.getValue(first.id)
                    NachosSearchRules.Hit(
                        tmdb = first.id.toLong(), series = series,
                        names = all.flatMap { listOfNotNull(it.title, it.name, it.originalTitle, it.originalName) }.filter { it.isNotBlank() }.distinct(),
                        year = (first.releaseDate ?: first.firstAirDate)?.take(4)?.toIntOrNull(),
                        imdb = NachosIds.allNames(if (series) "series" else "movie", "tmdb:${first.id}").firstOrNull { it.startsWith("tt") }
                    )
                }
            }
        }.awaitAll().flatten()
    }

    private suspend fun tmdbPage(query: String, series: Boolean, language: String) = try {
        tmdbApi.nachosList(if (series) "search/tv" else "search/movie", mapOf("api_key" to NachosKeys.tmdb, "query" to query, "language" to language, "include_adult" to "false", "page" to "1"))
            .body()?.results.orEmpty()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        emptyList()
    }

    companion object {
        const val ADDON_ID = "nachos.search"
        const val BASE_URL = "nachos-search://servers"
        private const val IMDB_AT_MOST = 12
        private const val KEEP_MS = 60_000L
        private const val TMDB_WAIT_MS = 8_000L
        private const val OWN_WAIT_MS = 10_000L
        fun isAddon(baseUrl: String?): Boolean = baseUrl == BASE_URL
    }
}
