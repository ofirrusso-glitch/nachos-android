package com.nuvio.tv.nachos

import com.nuvio.tv.data.mediaserver.ServerMatcher
import com.nuvio.tv.data.mediaserver.ServerMediaKind
import com.nuvio.tv.data.mediaserver.ServerRepository
import com.nuvio.tv.domain.model.CatalogRow
import com.nuvio.tv.domain.model.MetaPreview
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Nachos: rows from TMDB (trending, popular, streaming services…) show only what's on the
 * connected media server, so everything on Home plays. Titles, descriptions and posters still
 * come from TMDB in the app's language.
 */
@Singleton
class NachosAvailability @Inject constructor(
    @dagger.hilt.android.qualifiers.ApplicationContext private val context: android.content.Context,
    private val repository: ServerRepository,
    private val matcher: ServerMatcher
) {
    /** Title → (on the server, when checked). Kept on disk, so Home opens without asking the server again. */
    private val known = object : LinkedHashMap<String, Pair<Boolean, Long>>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Boolean, Long>>): Boolean = size > 6000
    }
    private val singly = Semaphore(6)
    private val file by lazy { java.io.File(context.filesDir, "nachos_availability.json") }
    @Volatile private var loaded = false
    private val saveScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
    private var saveJob: kotlinx.coroutines.Job? = null

    private fun load() {
        if (loaded) return
        synchronized(known) {
            if (loaded) return
            runCatching {
                if (file.exists()) {
                    val json = org.json.JSONObject(file.readText())
                    json.keys().forEach { k ->
                        val v = json.getJSONArray(k)
                        known[k] = (v.getInt(0) == 1) to v.getLong(1)
                    }
                }
            }
            loaded = true
        }
    }

    private fun scheduleSave() {
        saveJob?.cancel()
        saveJob = saveScope.launch {
            kotlinx.coroutines.delay(3_000L)
            val json = org.json.JSONObject()
            synchronized(known) { known.forEach { (k, v) -> json.put(k, org.json.JSONArray().put(if (v.first) 1 else 0).put(v.second)) } }
            runCatching {
                val tmp = java.io.File(file.path + ".tmp")
                tmp.writeText(json.toString())
                tmp.renameTo(file)
            }
        }
    }

    private fun fresh(entry: Pair<Boolean, Long>): Boolean {
        val age = System.currentTimeMillis() - entry.second
        // Found titles rarely leave a server; missing ones are checked again sooner (new downloads).
        return if (entry.first) age < FOUND_TTL_MS else age < MISSING_TTL_MS
    }

    fun hasServer(): Boolean = repository.enabledConnections().isNotEmpty()

    /** The row with only the titles found on a connected server (order kept). */
    suspend fun filterToServer(row: CatalogRow): CatalogRow {
        if (!hasServer() || row.items.isEmpty()) return row
        return row.copy(items = filterItems(row.items))
    }

    /** Only the titles found on a connected server (all of them when there is no server). */
    suspend fun filterItems(items: List<MetaPreview>): List<MetaPreview> {
        if (!hasServer() || items.isEmpty()) return items
        return coroutineScope { items.map { item -> async { item.takeIf { isOnServer(it) } } }.awaitAll() }.filterNotNull()
    }

    /** For each title whether it's on a connected server; null when nobody could say. */
    suspend fun known(items: List<MetaPreview>): List<Boolean?> = coroutineScope {
        items.map { item -> async { check(item) } }.awaitAll()
    }

    suspend fun isOnServer(item: MetaPreview): Boolean = check(item) == true

    private suspend fun check(item: MetaPreview): Boolean? {
        val type = item.rawType
        val key = "$type:${item.id}"
        val kind = ServerMediaKind.fromContentType(type) ?: return false
        // The server's own list of each library, kept on this TV and read again in the background,
        // answers first. What was found out title by title came first before, so a new title on the
        // server stayed out of Home for up to six hours.
        val connections = repository.enabledConnections().filter { matcher.supports(it, kind) }
        val answers = connections.map { matcher.inLibraryIndex(it, type, item.id, item.imdbId, listOf(item.name), item.releaseInfo?.take(4)?.toIntOrNull()) }
        if (answers.any { it == true } || (answers.isNotEmpty() && answers.none { it == null })) return answers.any { it == true }
        load()
        synchronized(known) { known[key] }?.takeIf(::fresh)?.let { return it.first }
        val series = kind == ServerMediaKind.SERIES
        // A show counts when its first episode is there.
        val request = matcher.request(type, item.id, if (series) 1 else null, if (series) 1 else null) ?: return false
        val found = try {
            // (Several calls to the server for each title: a few at a time, so they don't hold back everything else.)
            singly.withPermit { withTimeoutOrNull(LOOKUP_TIMEOUT_MS) {
                repository.enabledConnections()
                    .filter { matcher.supports(it, kind) }
                    .any { matcher.match(it, request, forceRefresh = false).isNotEmpty() }
            } } ?: return null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return null
        }
        synchronized(known) { known[key] = found to System.currentTimeMillis() }
        scheduleSave()
        return found
    }

    private companion object {
        const val LOOKUP_TIMEOUT_MS = 8_000L
        const val FOUND_TTL_MS = 7 * 24 * 3_600_000L
        const val MISSING_TTL_MS = 6 * 3_600_000L
    }
}

@EntryPoint
@InstallIn(SingletonComponent::class)
interface NachosAvailabilityEntryPoint {
    fun nachosAvailability(): NachosAvailability
}
