package com.nuvio.tv.nachos

import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.domain.model.WatchedItem
import org.json.JSONObject

/** One change of the history shared by every device (see CONTRACT-v28, section 1). Times in ms. */
data class NachosHistoryItem(
    val key: String,
    val position: Long = 0,
    val duration: Long = 0,
    /** When it was stopped there; null: this change says nothing about progress. */
    val progressAt: Long? = null,
    val watched: Boolean = false,
    val watchedAt: Long? = null,
    val name: String? = null,
    val poster: String? = null,
    val source: String = "nachos"
) {
    val series: Boolean get() = key.startsWith("series:")
    /** "movie:tmdb:603" / "series:tmdb:1396": the title without season and episode. */
    val title: String get() = key.split(':').take(3).joinToString(":")
    val season: Int? get() = if (series) key.split(':').getOrNull(3)?.toIntOrNull() else null
    val episode: Int? get() = if (series) key.split(':').getOrNull(4)?.toIntOrNull() else null
    val removesProgress: Boolean get() = progressAt != null && position == 0L && duration == 0L

    fun toJson(): JSONObject = JSONObject().put("key", key).put("source", source).apply {
        progressAt?.let { put("progress", JSONObject().put("position", position).put("duration", duration).put("at", it)) }
        watchedAt?.let { put("watched", JSONObject().put("value", watched).put("at", it)) }
        val meta = JSONObject()
        name?.takeIf { it.isNotBlank() }?.let { meta.put("name", it.take(200)) }
        poster?.takeIf { NachosHistoryRules.isPublicPicture(it) }?.let { meta.put("poster", it) }
        if (meta.length() > 0) put("meta", meta)
    }

    companion object {
        fun fromJson(j: JSONObject): NachosHistoryItem? {
            val key = j.optString("key").takeIf { NachosHistoryRules.KEY.matches(it) } ?: return null
            val p = j.optJSONObject("progress")
            val w = j.optJSONObject("watched")
            val meta = j.optJSONObject("meta")
            return NachosHistoryItem(
                key = key,
                position = p?.optLong("position") ?: 0, duration = p?.optLong("duration") ?: 0, progressAt = p?.optLong("at"),
                watched = w?.optBoolean("value") ?: false, watchedAt = w?.optLong("at"),
                name = meta?.optString("name")?.takeIf { it.isNotBlank() },
                poster = meta?.optString("poster")?.takeIf { it.isNotBlank() },
                source = j.optString("source", "nachos")
            )
        }
    }
}

/** The rules of the shared history that need no network or storage. */
object NachosHistoryRules {
    val KEY = Regex("^(movie:(tmdb:\\d{1,10}|imdb:tt\\d{5,10})|series:(tmdb:\\d{1,10}|imdb:tt\\d{5,10}):\\d{1,5}:\\d{1,5})$")

    /** The media server's own pictures carry its address (and sometimes a token): never sent. */
    fun isPublicPicture(url: String): Boolean =
        url.startsWith("https://image.tmdb.org/") || Regex("^/[A-Za-z0-9]+\\.(jpg|png|webp)$").matches(url)

    fun picture(poster: String?): String? = when {
        poster == null -> null
        poster.startsWith("/") -> "https://image.tmdb.org/t/p/w500$poster"
        poster.startsWith("https://") -> poster
        else -> null
    }

    /** The shared key, from the title's shared name and the episode; null when it isn't one we share. */
    fun key(title: String, season: Int?, episode: Int?): String? {
        val series = title.startsWith("series:")
        if (series && (season == null || episode == null)) return null
        return (if (series) "$title:$season:$episode" else title).takeIf { KEY.matches(it) }
    }

    /** What is stored on this TV for one entry, as it's told to the others. */
    fun ofProgress(key: String, p: WatchProgress): NachosHistoryItem? {
        if (p.lastWatched <= 0) return null
        val finished = p.isCompleted()
        // "Mark as watched" without playing stores 1 of 1 ms: only that it was watched is told.
        val real = p.duration > 1L
        if (!real && !finished) return null
        return NachosHistoryItem(
            key = key,
            position = if (real) p.position else 0, duration = if (real) p.duration else 0,
            progressAt = p.lastWatched.takeIf { real },
            watched = finished, watchedAt = p.lastWatched.takeIf { finished },
            name = p.name, poster = p.poster
        )
    }

    fun ofWatched(key: String, w: WatchedItem): NachosHistoryItem? =
        if (w.watchedAt <= 0) null
        else NachosHistoryItem(key = key, watched = true, watchedAt = w.watchedAt, name = w.title, poster = w.poster)

    /** Two things known about the same episode, each part from the later one. */
    fun join(a: NachosHistoryItem, b: NachosHistoryItem): NachosHistoryItem {
        val p = if ((b.progressAt ?: -1) > (a.progressAt ?: -1)) b else a
        val w = if ((b.watchedAt ?: -1) > (a.watchedAt ?: -1)) b else a
        return p.copy(watched = w.watched, watchedAt = w.watchedAt, name = p.name?.ifBlank { null } ?: w.name, poster = p.poster ?: w.poster)
    }

    /** The parts of [item] the backend doesn't have yet, or null. [seen]: the times it is known to have. */
    fun news(item: NachosHistoryItem, seen: Pair<Long, Long>?): NachosHistoryItem? {
        val p = item.progressAt?.takeIf { it > (seen?.first ?: 0) }
        val w = item.watchedAt?.takeIf { it > (seen?.second ?: 0) }
        return if (p == null && w == null) null else item.copy(progressAt = p, watchedAt = w)
    }

    /** What an entry from another device does to the one here ([here] = null: there is none). */
    sealed interface Effect {
        data object Nothing : Effect
        data object Remove : Effect
        data class Save(val position: Long, val duration: Long, val at: Long) : Effect
    }

    fun onProgress(item: NachosHistoryItem, here: WatchProgress?): Effect {
        val at = item.progressAt
        val mine = here?.lastWatched ?: 0L
        val finishedAt = item.watchedAt?.takeIf { item.watched }
        // Marked as watched somewhere else, later than where it was stopped: no longer "continue".
        if (finishedAt != null && finishedAt > mine && finishedAt >= (at ?: 0L) && here != null && here.isInProgress()) {
            val length = maxOf(here.duration, item.duration, 1L)
            return Effect.Save(length, length, finishedAt)
        }
        if (at == null || at <= mine) return Effect.Nothing
        if (item.removesProgress) return if (here == null) Effect.Nothing else Effect.Remove
        return Effect.Save(item.position, item.duration, at)
    }
}
