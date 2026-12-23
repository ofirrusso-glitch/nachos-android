package com.nuvio.tv.nachos

import com.nuvio.tv.core.tracking.TrackingExternalIds
import com.nuvio.tv.data.mediaserver.ServerMediaKind
import com.nuvio.tv.data.remote.api.TmdbApi
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/** Asks TMDB, once for each number, in which year the title it belongs to came out. See [NachosWrongIds]. */
@Singleton
class NachosClaims @Inject constructor(private val api: TmdbApi) {
    private val years = ConcurrentHashMap<String, Int>() // 0: TMDB has no such title, or no date for it

    suspend fun isWrong(kind: ServerMediaKind, ids: TrackingExternalIds, itemYear: Int?): Boolean =
        itemYear != null && NachosWrongIds.isWrong(year(kind, ids)?.takeIf { it > 0 }, itemYear)

    private suspend fun year(kind: ServerMediaKind, ids: TrackingExternalIds): Int? {
        val series = kind == ServerMediaKind.SERIES
        val path = ids.tmdb?.let { (if (series) "tv/" else "movie/") + it } ?: ids.imdb?.let { "find/$it" } ?: return null
        years["$series|$path"]?.let { return it }
        val found = try {
            withTimeoutOrNull(WAIT_MS) {
                val answer = api.nachosDates(path, mapOf("api_key" to NachosKeys.tmdb) + if (ids.tmdb == null) mapOf("external_source" to "imdb_id") else emptyMap())
                val body = answer.body()
                when {
                    body != null -> (body.date ?: (if (series) body.shows else body.movies)?.firstOrNull()?.date)?.take(4)?.toIntOrNull() ?: 0
                    answer.code() == 404 -> 0
                    else -> null
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        // (No answer: asked again the next time.)
        return found?.also { years["$series|$path"] = it }
    }

    private companion object { const val WAIT_MS = 5_000L }
}
