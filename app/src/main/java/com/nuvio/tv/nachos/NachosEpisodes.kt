package com.nuvio.tv.nachos

import com.nuvio.tv.data.mediaserver.ServerCatalog
import com.nuvio.tv.data.mediaserver.ServerItemRef
import com.nuvio.tv.data.mediaserver.ServerMatcher
import com.nuvio.tv.data.mediaserver.ServerMediaKind
import com.nuvio.tv.data.mediaserver.ServerRepository
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.domain.model.Video
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Nachos: a show's page lists only the episodes that can be played — the ones whose files are on
 * the media server(s) — not every episode TMDB knows. Seasons with none of them disappear, and
 * the counts follow.
 */
@Singleton
class NachosEpisodes @Inject constructor(
    private val repository: ServerRepository,
    private val matcher: ServerMatcher,
    private val catalog: ServerCatalog
) {
    /**
     * (season, episode) of every episode with a file, across the servers; null when it can't be
     * told (no server answered), so nothing is hidden by mistake.
     */
    suspend fun available(meta: Meta): Set<Pair<Int, Int>>? {
        if (ServerItemRef.isServerId(meta.id)) {
            // A show from the server itself: its own list, without the ones marked missing.
            return meta.videos.filter { it.available != false && it.season != null && it.episode != null }
                .mapTo(HashSet()) { it.season!! to it.episode!! }
        }
        val connections = repository.enabledConnections().filter { matcher.supports(it, ServerMediaKind.SERIES) }
        if (connections.isEmpty()) return null
        var answered = false
        val found = HashSet<Pair<Int, Int>>()
        for (connection in connections) {
            try {
                val shows = withTimeoutOrNull(LOOKUP_TIMEOUT_MS) {
                    matcher.seriesItems(connection, meta.apiType.ifBlank { "series" }, meta.id)
                } ?: continue
                answered = true
                for (show in shows) {
                    val videos = withTimeoutOrNull(LOOKUP_TIMEOUT_MS) { catalog.details(show).meta.videos } ?: continue
                    videos.filter { it.available != false && it.season != null && it.episode != null }
                        .forEach { found += it.season!! to it.episode!! }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // This server couldn't be asked: it doesn't count as "has none".
            }
        }
        return if (answered) found else null
    }

    /** [meta] with only the playable episodes (all of them kept when it can't be told). */
    suspend fun onlyAvailable(meta: Meta): Meta {
        if (meta.videos.none { it.season != null && it.episode != null }) return meta
        val have = available(meta) ?: return meta
        val kept: List<Video> = meta.videos.filter { v ->
            val s = v.season
            val e = v.episode
            // Specials or videos without numbers aren't episodes of a season: kept only if marked available.
            if (s == null || e == null) v.available != false else (s to e) in have
        }
        return meta.copy(videos = kept)
    }

    private companion object {
        const val LOOKUP_TIMEOUT_MS = 10_000L
    }
}

@dagger.hilt.EntryPoint
@dagger.hilt.InstallIn(dagger.hilt.components.SingletonComponent::class)
interface NachosEpisodesEntryPoint {
    fun nachosEpisodes(): NachosEpisodes
}
