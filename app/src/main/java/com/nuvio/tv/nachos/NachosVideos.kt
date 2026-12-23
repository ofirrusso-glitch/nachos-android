package com.nuvio.tv.nachos

import com.nuvio.tv.R
import com.nuvio.tv.data.mediaserver.ServerMatcher
import com.nuvio.tv.data.mediaserver.ServerRepository
import com.nuvio.tv.domain.model.MetaTrailer
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException

/** The row under a title's information: trailers, clips and what else there is (CONTRACT-v30 §7). No Android, no network. */
object NachosVideoRules {
    private const val MOST = 20
    private val order = listOf("trailer", "teaser", "clip", "featurette", "behindthescenes", "bloopers")

    /** "Behind the Scenes" and "BehindTheScenes" are one kind: TMDB and Jellyfin write it each their own way. */
    fun kind(type: String?): String = type.orEmpty().filter { it.isLetterOrDigit() }.lowercase()

    fun place(type: String?): Int = order.indexOf(kind(type)).let { if (it < 0) order.size else it }

    /** The media server's own first, then the others; each video once, the kinds in their order and what came first inside a kind first. */
    fun row(server: List<MetaTrailer>, others: List<MetaTrailer>): List<MetaTrailer> =
        (server.sortedBy { place(it.type) } + others.sortedBy { place(it.type) }).filter { it.playbackKey != null }.distinctBy { it.playbackKey }.take(MOST)

    fun label(type: String?): Int? = when (kind(type)) {
        "trailer" -> R.string.nachos_video_trailer
        "teaser" -> R.string.nachos_video_teaser
        "clip", "scene" -> R.string.nachos_video_clip
        "featurette", "short" -> R.string.nachos_video_featurette
        "behindthescenes" -> R.string.nachos_video_behind
        "bloopers" -> R.string.nachos_video_bloopers
        "deletedscene" -> R.string.nachos_video_deleted
        "interview" -> R.string.nachos_video_interview
        "" -> null
        else -> R.string.nachos_video_other
    }
}

/** Trailers and extras that lie next to a title on the media server. */
@Singleton
class NachosExtras @Inject constructor(private val repository: ServerRepository, private val matcher: ServerMatcher) {
    suspend fun of(type: String, id: String): List<MetaTrailer> {
        repository.ensureLoaded()
        for (connection in repository.enabledConnections()) {
            try {
                val item = matcher.titleItems(connection, type, id).firstOrNull() ?: continue
                val found = repository.call(connection.id) { provider, session -> provider.extras(session, item.itemId) }
                if (found.isNotEmpty()) return found
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The row then shows what TMDB has.
            }
        }
        return emptyList()
    }
}
