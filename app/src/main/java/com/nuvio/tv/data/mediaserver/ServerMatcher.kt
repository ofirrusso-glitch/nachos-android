package com.nuvio.tv.data.mediaserver

import android.util.Log
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.tmdb.TmdbMetadataService
import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.core.tracking.TrackingExternalIds
import com.nuvio.tv.core.tracking.parseTrackingExternalIds
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.domain.repository.MetaRepository
import java.time.LocalDate
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

data class MatchRequest(
    val kind: ServerMediaKind,
    val parentId: String,
    val ids: TrackingExternalIds,
    val season: Int? = null,
    val episode: Int? = null,
    val name: String? = null,
    val year: Int? = null
)

class LibraryIndex(val entries: List<ServerIndexEntry>) {
    private val idsByItem = entries.associate { it.itemId to it.ids }
    private val itemsByKey: Map<String, Set<String>> = entries
        .flatMap { entry -> entry.ids.keys().map { it to entry.itemId } }
        .groupBy({ it.first }, { it.second })
        .mapValues { it.value.toSet() }

    private val kinds: Map<String, ServerMediaKind?> = entries.associate { it.itemId to it.kind }

    /** [kind]: only movies or only shows (their TMDB numbers are counted apart, and a library can hold both). */
    fun lookup(ids: TrackingExternalIds, kind: ServerMediaKind? = null): List<String> =
        ids.keys()
            .flatMap { itemsByKey[it].orEmpty() }
            .distinct()
            .filterNot { itemId -> idsByItem[itemId]?.conflictsWith(ids) == true }
            .filter { itemId -> kind == null || kinds[itemId] == null || kinds[itemId] == kind }

    /** Nachos: titles the server has neither a TMDB nor an IMDb id for, by the words of their names. */
    private val byName: Map<List<String>, List<ServerIndexEntry>> by lazy {
        entries.filter { it.ids.tmdb == null && it.ids.imdb == null }
            .flatMap { entry -> entry.names.map { com.nuvio.tv.nachos.NachosTitleWords.words(it) }.distinct().filter { it.isNotEmpty() }.map { it to entry } }
            .groupBy({ it.first }, { it.second })
    }

    fun lookupByName(names: List<String>, year: Int?, kind: ServerMediaKind): List<String> =
        names.flatMap { byName[com.nuvio.tv.nachos.NachosTitleWords.words(it)].orEmpty() }
            .filter { (it.kind == null || it.kind == kind) && yearsClose(year, it.year) }
            .map { it.itemId }.distinct()

    /**
     * Nachos: titles that carry a number, by a quick key of their names (the key's upper bits, then the
     * entry's place). A library of 75,000 titles takes this in a moment; the real comparison comes after.
     */
    private val numbered: LongArray by lazy {
        val keys = ArrayList<Long>()
        entries.forEachIndexed { i, e -> if (e.year != null && (e.ids.tmdb != null || e.ids.imdb != null)) e.names.mapTo(HashSet()) { quickKey(it) }.forEach { keys += (it shl PLACE_BITS) or i.toLong() } }
        keys.toLongArray().also { it.sort() }
    }

    /** Titles with one of [names] and this [year] whose number is another title's: perhaps this one, under a wrong number. */
    fun otherwiseNumbered(names: List<String>, year: Int?, kind: ServerMediaKind): List<ServerIndexEntry> {
        if (year == null || names.isEmpty()) return emptyList()
        val wanted = names.map(com.nuvio.tv.nachos.NachosTitleWords::plainWords).filter { it.isNotEmpty() }
        return names.mapTo(HashSet()) { quickKey(it) }.flatMap { key ->
            val from = key shl PLACE_BITS
            var at = numbered.binarySearch(from).let { if (it < 0) -it - 1 else it }
            buildList { while (at < numbered.size && numbered[at] ushr PLACE_BITS == from ushr PLACE_BITS) add(entries[(numbered[at++] and PLACE_MASK).toInt()]) }
        }.distinct().filter { e ->
            (e.kind == null || e.kind == kind) && kotlin.math.abs(e.year!! - year) <= 1 && e.names.any { com.nuvio.tv.nachos.NachosTitleWords.plainWords(it) in wanted }
        }
    }

    private companion object {
        const val PLACE_BITS = 21
        const val PLACE_MASK = (1L shl PLACE_BITS) - 1

        /** Letters and digits only, without "the" in front and a mark like "(IL)" at the end. */
        fun quickKey(name: String): Long {
            val end = if (name.endsWith(')')) name.lastIndexOf('(').takeIf { it > 0 } ?: name.length else name.length
            val start = if (name.startsWith("the ", ignoreCase = true)) 4 else 0
            var h = 1125899906842597L
            for (i in start until end) { val c = name[i]; if (c.isLetterOrDigit()) h = 31 * h + c.lowercaseChar().code }
            return (h xor (h ushr 40)) and ((1L shl (62 - PLACE_BITS)) - 1)
        }
    }

    /** The IMDb id the server has for a TMDB title. */
    private val imdbs: Map<Pair<ServerMediaKind?, Long>, String> by lazy {
        entries.mapNotNull { e -> e.ids.tmdb?.let { t -> e.ids.imdb?.let { (e.kind to t) to it } } }.toMap()
    }

    fun imdbOf(tmdb: Long, kind: ServerMediaKind): String? = imdbs[kind to tmdb] ?: imdbs[null to tmdb]
}

/** Nachos: the libraries' lists between two runs of the app. */
interface LibraryIndexStore {
    /** The list, and when it was made. */
    fun read(key: String): Pair<List<ServerIndexEntry>, Long>?
    fun write(key: String, entries: List<ServerIndexEntry>, madeAt: Long)
}

/** Items among [entries] whose provider ids are [query]'s; the year only guards matches that do not rest on the IMDb id. */
internal fun verifiedTitleMatches(entries: List<ServerIndexEntry>, query: ServerTitleQuery): List<String> {
    val byItem = entries.associateBy { it.itemId }
    return LibraryIndex(entries).lookup(query.ids).filter { itemId ->
        val entry = byItem.getValue(itemId)
        (entry.ids.imdb != null && query.ids.imdb != null) || yearsClose(query.year, entry.year)
    }
}

@Singleton
class ServerMatcher internal constructor(
    private val repository: ServerRepository,
    private val tmdbService: TmdbService,
    private val metaRepository: MetaRepository,
    private val store: LibraryIndexStore? = null,
    private val claims: com.nuvio.tv.nachos.NachosClaims? = null,
    private val originalTitle: (tmdbId: Long, kind: ServerMediaKind) -> String? = { _, _ -> null }
) {
    @Inject
    constructor(
        repository: ServerRepository,
        tmdbService: TmdbService,
        metaRepository: MetaRepository,
        tmdbMetadata: TmdbMetadataService,
        store: com.nuvio.tv.nachos.NachosLibraryIndexStore,
        claims: com.nuvio.tv.nachos.NachosClaims
    ) : this(
        claims = claims,
        repository = repository,
        tmdbService = tmdbService,
        metaRepository = metaRepository,
        originalTitle = { tmdbId, kind ->
            tmdbMetadata.cachedOriginalTitle(tmdbId.toString(), ContentType.fromString(kind.contentType))
        },
        store = store
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val indexes = mutableMapOf<String, IndexBuild>()
    private val refreshing = mutableSetOf<String>()
    private val changed = kotlinx.coroutines.flow.MutableStateFlow(0)

    /** Nachos: goes up when a library turned out to hold something else than its last list. */
    val libraryChanges: kotlinx.coroutines.flow.StateFlow<Int> = changed
    private val lookups = object : LinkedHashMap<LookupKey, TitleLookup>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<LookupKey, TitleLookup>): Boolean =
            size > LOOKUP_CACHE_SIZE
    }
    private val convertedImdb = mutableMapOf<Long, String>()
    private val titleNames = object : LinkedHashMap<String, TitleName>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, TitleName>): Boolean =
            size > TITLE_NAME_CACHE_SIZE
    }

    init {
        // Another wrong number was found: the lists that are ready take it at once.
        scope.launch {
            com.nuvio.tv.nachos.NachosWrongIds.version.collect { version ->
                if (version == 0) return@collect
                val ready = synchronized(lock) { indexes.values.filter { it.ready != null } }
                ready.forEach { build -> build.ready = LibraryIndex(corrected(build.ready!!.entries)) }
                synchronized(lock) { lookups.clear() }
                changed.value += 1
            }
        }
    }

    private fun corrected(entries: List<ServerIndexEntry>): List<ServerIndexEntry> = entries.map { e ->
        val ids = com.nuvio.tv.nachos.NachosWrongIds.corrected(e.kind ?: kindOfLibrary(e), e.ids, e.year)
        if (ids === e.ids) e else e.copy(ids = ids)
    }

    /** Of an entry whose library holds one kind only: the one a wrong number is known for. */
    private fun kindOfLibrary(e: ServerIndexEntry): ServerMediaKind? = listOf(ServerMediaKind.SERIES, ServerMediaKind.MOVIE)
        .firstOrNull { com.nuvio.tv.nachos.NachosWrongIds.corrected(it, e.ids, e.year) !== e.ids }

    /** The server's items that are this title under another title's number; what is found is remembered. */
    private suspend fun underWrongNumber(index: LibraryIndex, names: List<String>, year: Int?, kind: ServerMediaKind, tmdb: Long?): List<String> {
        val checker = claims ?: return emptyList()
        if (tmdb == null) return emptyList()
        return index.otherwiseNumbered(names, year, kind).filter { it.ids.tmdb != tmdb && checker.isWrong(kind, it.ids, it.year) }
            .onEach { com.nuvio.tv.nachos.NachosWrongIds.learn(kind, it.ids, it.year!!, tmdb) }.map { it.itemId }
    }

    fun request(type: String, videoId: String, season: Int?, episode: Int?): MatchRequest? {
        val title = titleRequest(type, videoId) ?: return null
        if (title.kind == ServerMediaKind.MOVIE) return title
        val position = videoId.split(':').drop(parentSize(videoId)).map { it.toIntOrNull() }.takeIf { it.size == 2 }
        val requestedSeason = season ?: position?.get(0) ?: return null
        val requestedEpisode = episode ?: position?.get(1) ?: return null
        return title.copy(season = requestedSeason, episode = requestedEpisode)
    }

    private fun titleRequest(type: String, contentId: String): MatchRequest? {
        if (ServerItemRef.isServerId(contentId)) return null
        val kind = ServerMediaKind.fromContentType(type) ?: return null
        val parentId = contentId.split(':').take(parentSize(contentId)).joinToString(":")
        val meta = metaRepository.getCachedMeta(type, parentId)
        val metaImdb = meta?.imdbId?.takeIf { it.startsWith("tt") }
        val ids = parseTrackingExternalIds(parentId).mergeMissing(TrackingExternalIds(imdb = metaImdb))
        if (ids.catalogIds().isEmpty()) return null
        val nameKey = "${kind.contentType}:$parentId"
        val title = meta?.titleName()?.also { synchronized(lock) { titleNames[nameKey] = it } }
            ?: synchronized(lock) { titleNames[nameKey] }
        return MatchRequest(kind, parentId, ids, name = title?.name, year = title?.year)
    }

    private fun parentSize(id: String): Int = if (id.startsWith("tt")) 1 else 2

    fun supports(connection: ServerConnection, kind: ServerMediaKind): Boolean =
        connection.selectedLibraries(kind).isNotEmpty() &&
            repository.provider(connection)?.supports(ServerCapability.EXTERNAL_ID_LOOKUP) == true

    suspend fun match(connection: ServerConnection, request: MatchRequest, forceRefresh: Boolean): List<ServerItemRef> {
        val itemIds = titleItemIds(connection, request, forceRefresh)
        if (request.kind == ServerMediaKind.MOVIE) return itemIds.map { ServerItemRef(connection.id, it) }
        val season = request.season ?: return emptyList()
        val episode = request.episode ?: return emptyList()
        val catalogDate = metaRepository.getCachedMeta(request.kind.contentType, request.parentId)
            ?.videos
            ?.firstOrNull { it.season == season && it.episode == episode }
            ?.released
        return itemIds.mapNotNull { seriesId ->
            val match = repository.call(connection.id) { provider, session ->
                provider.findEpisode(session, seriesId, season, episode)
            } ?: return@mapNotNull null
            match.takeIf { datesCompatible(catalogDate, it.premiereDate) }?.let { ServerItemRef(connection.id, it.itemId) }
        }
    }

    /**
     * Nachos: whether a title is in [connection]'s libraries, answered from one index of each whole
     * library (built once, kept for minutes) instead of several calls per title. Null when the
     * title has no usable id or the index couldn't be built (then the per-title lookup is used).
     */
    suspend fun inLibraryIndex(connection: ServerConnection, type: String, videoId: String, imdbId: String?, names: List<String> = emptyList(), year: Int? = null): Boolean? {
        if (ServerItemRef.isServerId(videoId)) return null
        val kind = ServerMediaKind.fromContentType(type) ?: return null
        val parentId = videoId.split(':').take(parentSize(videoId)).joinToString(":")
        val ids = parseTrackingExternalIds(parentId)
            .mergeMissing(TrackingExternalIds(imdb = imdbId?.takeIf { it.startsWith("tt") }))
        if (ids.catalogIds().isEmpty()) return null
        val libraries = connection.selectedLibraries(kind)
        if (libraries.isEmpty()) return false
        return try {
            libraries.any { library -> 
                val index = index(connection, library, forceRefresh = false)
                index.lookup(ids, kind).isNotEmpty() || index.lookupByName(names, year, kind).isNotEmpty() ||
                    underWrongNumber(index, names, year, kind, ids.tmdb).isNotEmpty()
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            null
        }
    }

    /** Nachos: IMDb ids by TMDB number from the server's own list, when it's loaded already. */
    fun knownImdb(kind: ServerMediaKind, tmdb: Long): String? = synchronized(lock) { indexes.values.toList() }
        .firstNotNullOfOrNull { build -> build.ready?.imdbOf(tmdb, kind) }

    /** Nachos: everything of [kind] in [connection]'s libraries that [wanted] accepts, for the search. */
    suspend fun titlesWhere(connection: ServerConnection, kind: ServerMediaKind, wanted: (ServerIndexEntry) -> Boolean): List<ServerIndexEntry> =
        connection.selectedLibraries(kind).flatMap { library ->
            try {
                index(connection, library, forceRefresh = false).entries.filter { (it.kind == null || it.kind == kind) && wanted(it) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                emptyList() // one library that can't be read doesn't hide what the others have
            }
        }.distinctBy { it.itemId }

    /**
     * Nachos: the show's own items on [connection] (one per library it's in), for listing which of
     * its episodes are really there. Empty when the show isn't on this server.
     */
    suspend fun seriesItems(connection: ServerConnection, type: String, contentId: String): List<ServerItemRef> {
        val request = titleRequest(type, contentId) ?: return emptyList()
        if (request.kind != ServerMediaKind.SERIES) return emptyList()
        return titleItemIds(connection, request, forceRefresh = false).map { ServerItemRef(connection.id, it) }
    }

    /** Nachos: the title's own items on [connection], a movie or a show. */
    suspend fun titleItems(connection: ServerConnection, type: String, contentId: String): List<ServerItemRef> {
        ServerItemRef.parse(contentId)?.let { return if (it.connectionId == connection.id) listOf(it) else emptyList() }
        val request = titleRequest(type, contentId) ?: return emptyList()
        return titleItemIds(connection, request, forceRefresh = false).map { ServerItemRef(connection.id, it) }
    }

    private suspend fun titleItemIds(connection: ServerConnection, request: MatchRequest, forceRefresh: Boolean): List<String> {
        val found = titleItemIdsById(connection, request, forceRefresh)
        if (found.isNotEmpty()) return found
        // Nachos: a title the server has no TMDB or IMDb id for (Israeli shows often have only a TVDB one).
        val names = listOfNotNull(request.name, request.ids.tmdb?.let { originalTitle(it, request.kind) })
            .ifEmpty { listOfNotNull(synchronized(lock) { titleNames["${request.kind.contentType}:${request.parentId}"] }?.name) }
        if (names.isEmpty()) return found
        return connection.selectedLibraries(request.kind).flatMap { library ->
            try {
                // (A first list of a large library goes on being made; playing doesn't wait for all of it.)
                kotlinx.coroutines.withTimeoutOrNull(NAME_WAIT_MS) { index(connection, library, forceRefresh = false) }
                    ?.let { index ->
                        (if (request.ids.tmdb != null) index.lookup(TrackingExternalIds(tmdb = request.ids.tmdb), request.kind) else emptyList())
                            .ifEmpty { index.lookupByName(names, request.year, request.kind) }
                            .ifEmpty { underWrongNumber(index, names, request.year, request.kind, request.ids.tmdb) }
                    }.orEmpty()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                emptyList()
            }
        }.distinct()
    }

    private suspend fun titleItemIdsById(connection: ServerConnection, request: MatchRequest, forceRefresh: Boolean): List<String> {
        val ids = withConvertedIds(request)
        val libraries = connection.selectedLibraries(request.kind)
        val original = ids.tmdb?.let { originalTitle(it, request.kind) }?.takeIf { it.isNotBlank() }
        val query = ServerTitleQuery(ids, request.name, request.year, original)
        lookupItemIds(connection, request.kind, query, libraries, forceRefresh)?.let { return it }
        if (request.name == null) {
            fetchTitleName(request)?.let { title ->
                val named = query.copy(name = title.name, year = title.year)
                lookupItemIds(connection, request.kind, named, libraries, forceRefresh)?.let { return it }
            }
        }
        return libraries
            .flatMap { library -> index(connection, library, forceRefresh).lookup(ids, request.kind) }
            .distinct()
    }

    private suspend fun lookupItemIds(
        connection: ServerConnection,
        kind: ServerMediaKind,
        query: ServerTitleQuery,
        libraries: List<ServerLibrary>,
        forceRefresh: Boolean
    ): List<String>? {
        val lookup = lookup(connection, kind, query, libraries, forceRefresh)
        var answered = false
        val itemIds = withTimeoutOrNull(LOOKUP_WAIT_MS) { lookup.result.await().also { answered = true } }
        if (!answered) throw ServerException(ServerFailure.INCOMPLETE)
        return itemIds
    }

    private fun lookup(
        connection: ServerConnection,
        kind: ServerMediaKind,
        query: ServerTitleQuery,
        libraries: List<ServerLibrary>,
        forceRefresh: Boolean
    ): TitleLookup {
        val key = LookupKey(connection.id, kind, query)
        val revision = repository.uiState.value.revision
        val now = System.currentTimeMillis()
        val lookup = synchronized(lock) {
            lookups[key]?.takeIf { existing ->
                !forceRefresh && !existing.failed && existing.revision == revision && now - existing.startedAtMs < LOOKUP_TTL_MS
            }?.let { return it }
            TitleLookup(revision, now).also { lookups[key] = it }
        }
        scope.launch {
            try {
                lookup.result.complete(findTitle(connection, query, libraries))
            } catch (error: Throwable) {
                lookup.failed = true
                lookup.result.completeExceptionally(error)
                if (error is CancellationException) throw error
            }
        }
        return lookup
    }

    private suspend fun findTitle(
        connection: ServerConnection,
        query: ServerTitleQuery,
        libraries: List<ServerLibrary>
    ): List<String>? = coroutineScope {
        val found = libraries.map { library ->
            async { repository.call(connection.id) { provider, session -> provider.lookupTitle(session, library, query) } }
        }.awaitAll()
        if (found.any { it == null }) return@coroutineScope null
        found.flatMap { verifiedTitleMatches(it.orEmpty(), query) }.distinct()
    }

    private suspend fun index(connection: ServerConnection, library: ServerLibrary, forceRefresh: Boolean): LibraryIndex {
        val build = build(connection, library, forceRefresh)
        return withTimeoutOrNull(INDEX_WAIT_MS) { build.result.await().let { build.ready ?: it } } ?: run {
            Log.w(TAG, "${connection.providerId} library ${library.name} was not indexed within ${INDEX_WAIT_MS}ms")
            throw ServerException(ServerFailure.INCOMPLETE)
        }
    }

    private fun build(connection: ServerConnection, library: ServerLibrary, forceRefresh: Boolean): IndexBuild {
        val key = "${connection.id}:${library.id}"
        val revision = repository.uiState.value.revision
        val now = System.currentTimeMillis()
        // Nachos: a list that is a little old answers at once, and is read again meanwhile. Only
        // the first time ever does anyone wait for a whole library.
        var kept: IndexBuild? = null
        val build = synchronized(lock) {
            val existing = indexes[key]?.takeIf { !it.failed && it.revision == revision }
            if (existing != null && !forceRefresh) {
                if (now - existing.startedAtMs < INDEX_TTL_MS || refreshing.contains(key)) return existing
                if (existing.ready != null) kept = existing
            }
            indexes.values.removeAll { it.revision != revision }
            IndexBuild(revision, now).also { if (kept == null) indexes[key] = it else refreshing += key }
        }
        scope.launch {
            if (kept == null && !forceRefresh) store?.read(key)?.let { (entries, madeAt) ->
                build.ready = LibraryIndex(corrected(entries))
                build.result.complete(build.ready!!)
                if (now - madeAt < INDEX_TTL_MS) return@launch
            }
            try {
                val entries = fetchEntries(connection, library)
                Log.i(TAG, "Indexed ${entries.size} items in ${connection.providerId} library ${library.name} in ${System.currentTimeMillis() - now}ms")
                val index = LibraryIndex(entries)
                val before = (kept ?: build).ready
                build.ready = index
                build.result.complete(index)
                synchronized(lock) {
                    refreshing -= key
                    if (repository.uiState.value.revision == revision) indexes[key] = IndexBuild(revision, now).also { it.ready = index; it.result.complete(index) }
                }
                if (before != null && before.entries != entries) changed.value += 1
                store?.write(key, entries, System.currentTimeMillis())
            } catch (error: Throwable) {
                synchronized(lock) { refreshing -= key }
                val last = kept?.ready ?: build.ready
                if (last != null) {
                    // (Not asked again for a while: every row would start another try.)
                    synchronized(lock) {
                        if (repository.uiState.value.revision == revision) indexes[key] = IndexBuild(revision, System.currentTimeMillis()).also { it.ready = last; it.result.complete(last) }
                    }
                    if (error is CancellationException) throw error
                    Log.w(TAG, "Reading ${connection.providerId} library again failed; the last list stays")
                    return@launch
                }
                build.failed = true
                build.result.completeExceptionally(error)
                if (error is CancellationException) throw error
                Log.w(TAG, "Indexing ${connection.providerId} library ${library.name} failed", error)
            }
        }
        return kept ?: build
    }

    private suspend fun fetchEntries(connection: ServerConnection, library: ServerLibrary): List<ServerIndexEntry> {
        val entries = mutableListOf<ServerIndexEntry>()
        while (true) {
            val page = repository.call(connection.id) { provider, session ->
                provider.externalIdIndex(session, library, entries.size, INDEX_PAGE_SIZE)
            }
            entries += page.items
            val total = page.totalCount
            if (page.items.size < INDEX_PAGE_SIZE || (total != null && entries.size >= total)) return entries
        }
    }

    private suspend fun fetchTitleName(request: MatchRequest): TitleName? {
        val type = request.kind.contentType
        val result = withTimeoutOrNull(META_WAIT_MS) {
            runCatching { metaRepository.getMetaFromAllAddons(type, request.parentId).first { it !is NetworkResult.Loading } }.getOrNull()
        }
        val title = (result as? NetworkResult.Success)?.data?.titleName() ?: return null
        synchronized(lock) { titleNames["$type:${request.parentId}"] = title }
        return title
    }

    private suspend fun withConvertedIds(request: MatchRequest): TrackingExternalIds {
        val ids = withConvertedImdb(request)
        if (ids.tmdb != null) return ids
        val imdb = ids.imdb ?: return ids
        val tmdb = withTimeoutOrNull(CONVERSION_TIMEOUT_MS) {
            runCatching { tmdbService.ensureTmdbId(imdb, request.kind.contentType) }.getOrNull()
        }?.toLongOrNull() ?: return ids
        return ids.copy(tmdb = tmdb)
    }

    private suspend fun withConvertedImdb(request: MatchRequest): TrackingExternalIds {
        val ids = request.ids
        val tmdb = ids.tmdb
        if (ids.imdb != null || tmdb == null) return ids
        synchronized(lock) { convertedImdb[tmdb] }?.let { return ids.copy(imdb = it) }
        val imdb = withTimeoutOrNull(CONVERSION_TIMEOUT_MS) {
            runCatching { tmdbService.tmdbToImdb(tmdb.toInt(), request.kind.contentType) }.getOrNull()
        }?.takeIf { it.startsWith("tt") } ?: return ids
        synchronized(lock) { convertedImdb[tmdb] = imdb }
        return ids.copy(imdb = imdb)
    }

    private class IndexBuild(val revision: Int, val startedAtMs: Long) {
        val result = CompletableDeferred<LibraryIndex>()

        @Volatile
        var ready: LibraryIndex? = null

        @Volatile
        var failed = false
    }

    private data class TitleName(val name: String, val year: Int?)

    private fun Meta.titleName(): TitleName? = name.takeIf { it.isNotBlank() }?.let { TitleName(it, releaseYear()) }

    private data class LookupKey(
        val connectionId: String,
        val kind: ServerMediaKind,
        val query: ServerTitleQuery
    )

    private class TitleLookup(val revision: Int, val startedAtMs: Long) {
        val result = CompletableDeferred<List<String>?>()

        @Volatile
        var failed = false
    }

    private companion object {
        const val TAG = "ServerMatcher"
        const val INDEX_PAGE_SIZE = 500
        private const val NAME_WAIT_MS = 4_000L
        const val INDEX_TTL_MS = 10 * 60_000L
        const val INDEX_WAIT_MS = 12_000L
        const val LOOKUP_TTL_MS = 10 * 60_000L
        const val LOOKUP_WAIT_MS = 6_000L
        const val LOOKUP_CACHE_SIZE = 300
        const val CONVERSION_TIMEOUT_MS = 5_000L
        const val META_WAIT_MS = 3_000L
        const val TITLE_NAME_CACHE_SIZE = 200
    }
}

internal fun datesCompatible(catalogDate: String?, serverDate: String?): Boolean {
    val catalogDay = catalogDate?.epochDay() ?: return true
    val serverDay = serverDate?.epochDay() ?: return true
    return abs(catalogDay - serverDay) <= MAX_AIR_DATE_DRIFT_DAYS
}

private fun String.epochDay(): Long? = runCatching { LocalDate.parse(take(10)).toEpochDay() }.getOrNull()

private fun Meta.releaseYear(): Int? =
    listOfNotNull(releaseInfo, released).firstNotNullOfOrNull { YEAR.find(it)?.value?.toIntOrNull() }

private fun yearsClose(requested: Int?, server: Int?): Boolean =
    requested == null || server == null || abs(requested - server) <= MAX_YEAR_DRIFT

fun TrackingExternalIds.catalogIds(): List<String> = listOfNotNull(
    imdb,
    tmdb?.let { "tmdb:$it" },
    tvdb?.let { "tvdb:$it" },
    kitsu?.let { "kitsu:$it" },
    mal?.let { "mal:$it" },
    anilist?.let { "anilist:$it" },
    anidb?.let { "anidb:$it" },
    trakt?.let { "trakt:$it" },
    simkl?.let { "simkl:$it" }
)

private fun TrackingExternalIds.keys(): List<String> = catalogIds().map { it.lowercase() }

private fun TrackingExternalIds.conflictsWith(other: TrackingExternalIds): Boolean {
    val mine = catalogIds().associateBy { it.lowercase().substringBefore(':', "imdb") }
    return other.catalogIds().any { id ->
        val existing = mine[id.lowercase().substringBefore(':', "imdb")]
        existing != null && !existing.equals(id, ignoreCase = true)
    }
}

private val YEAR = Regex("""\b\d{4}\b""")

private const val MAX_AIR_DATE_DRIFT_DAYS = 2L
private const val MAX_YEAR_DRIFT = 1
