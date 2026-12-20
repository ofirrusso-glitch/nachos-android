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
    private val repository: ServerRepository,
    private val matcher: ServerMatcher
) {
    private val known = object : LinkedHashMap<String, Boolean>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>): Boolean = size > 4000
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
        val gate = Semaphore(6)
        return coroutineScope {
            items.map { item ->
                async { gate.withPermit { item.takeIf { isOnServer(it) } } }
            }.awaitAll()
        }.filterNotNull()
    }

    suspend fun isOnServer(item: MetaPreview): Boolean {
        val type = item.rawType
        val key = "$type:${item.id}"
        synchronized(known) { known[key] }?.let { return it }
        val kind = ServerMediaKind.fromContentType(type) ?: return false
        val series = kind == ServerMediaKind.SERIES
        // A show counts when its first episode is there.
        val request = matcher.request(type, item.id, if (series) 1 else null, if (series) 1 else null) ?: return false
        val found = try {
            withTimeoutOrNull(LOOKUP_TIMEOUT_MS) {
                repository.enabledConnections()
                    .filter { matcher.supports(it, kind) }
                    .any { matcher.match(it, request, forceRefresh = false).isNotEmpty() }
            } ?: return false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return false
        }
        synchronized(known) { known[key] = found }
        return found
    }

    private companion object {
        const val LOOKUP_TIMEOUT_MS = 8_000L
    }
}

@EntryPoint
@InstallIn(SingletonComponent::class)
interface NachosAvailabilityEntryPoint {
    fun nachosAvailability(): NachosAvailability
}
