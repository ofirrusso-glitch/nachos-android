package com.nuvio.tv.nachos

import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.domain.model.WatchedItem

/** One mark of a profile: "movie:tmdb:603", 2 loved, 1 liked, -1 not for me; [auto] when it came from watching to the end. */
data class NachosMark(val title: String, val signal: Int, val at: Long, val auto: Boolean)

/** What each part of "My Nachos" holds. The same on every platform (CONTRACT-v29 §7). */
object NachosMyRules {
    /** The taste part needs this many different titles watched or marked, or it would only be a guess. */
    const val TASTE_FROM = 10
    const val GENRES = 5

    /** Where a profile stopped: one card for a title, however often or under whichever id it was opened. */
    fun continueWatching(progress: List<WatchProgress>): List<WatchProgress> =
        progress.filter { it.isInProgress() }.sortedByDescending { it.lastWatched }.distinctBy { name(it.contentType, it.contentId) }

    /** Everything a profile watched or began, a show once, the latest first. */
    fun history(watched: List<WatchedItem>, progress: List<WatchProgress>): List<MetaPreview> {
        class Seen(val at: Long, val item: MetaPreview)
        val all = watched.map { Seen(it.watchedAt, preview(it.contentId, it.contentType, it.title, it.poster, year = it.releaseInfo)) } +
            progress.map { Seen(it.lastWatched, preview(it.contentId, it.contentType, it.name, it.poster, it.backdrop, it.logo)) }
        return all.groupBy { name(it.item.rawType, it.item.id) }.values
            .map { same ->
                val latest = same.maxBy { it.at }
                // An entry that came from another device can lack its picture; an older one of the same title may have it.
                val full = same.firstOrNull { !it.item.poster.isNullOrBlank() && it.item.name.isNotBlank() } ?: latest
                Seen(latest.at, if (latest.item.poster.isNullOrBlank() || latest.item.name.isBlank()) full.item else latest.item)
            }
            .sortedByDescending { it.at }.map { it.item }
    }

    /** What the person said they like. Watching something to the end isn't that: it is in the history. */
    fun liked(marks: List<NachosMark>): List<String> = marks.filter { it.signal > 0 && !it.auto }.sortedByDescending { it.at }.map { it.title }

    fun knowsTaste(history: List<MetaPreview>, marks: List<NachosMark>): Boolean =
        (history.map { name(it.rawType, it.id) } + marks.map { it.title }).toSet().size >= TASTE_FROM

    /**
     * The genres a profile keeps coming back to, with how much of the whole each is (0–1, strongest first).
     * A like counts for more than having watched, "not for me" takes away.
     */
    fun genres(history: List<MetaPreview>, marks: List<NachosMark>, cards: Map<String, MetaPreview>): List<Pair<String, Float>> {
        val weight = LinkedHashMap<String, Float>()
        fun add(title: String, card: MetaPreview?, by: Float) {
            (cards[title] ?: card)?.genres.orEmpty().take(3).forEachIndexed { i, genre -> weight[genre] = (weight[genre] ?: 0f) + by / (i + 1) }
        }
        history.forEach { add(name(it.rawType, it.id), it, 1f) }
        marks.filter { !it.auto }.forEach { add(it.title, null, when { it.signal >= 2 -> 3f; it.signal > 0 -> 2f; else -> -2f }) }
        val best = weight.entries.filter { it.value > 0f }.sortedByDescending { it.value }.take(GENRES)
        val top = best.firstOrNull()?.value ?: return emptyList()
        return best.map { it.key to it.value / top }
    }

    /** [item] with where the profile stands in it under its name: "S2 E5 · 12/62", or how much of a movie was seen. */
    fun standing(item: MetaPreview, s: NachosStanding): MetaPreview {
        val parts = listOfNotNull(
            if (s.episode > 0 && s.progress != null) "S${s.season} E${s.episode}" else null,
            if (s.title.startsWith("series:")) (if (s.watched > 0) s.episodes?.let { "${s.watched.coerceAtMost(it)}/$it" } else null) else s.progress?.let { "${(it * 100).toInt()}%" }
        )
        // (Left to right also inside a Hebrew line: 12/62 is not 62/12.)
        return if (parts.isEmpty()) item else item.copy(releaseInfo = "\u2066" + parts.joinToString(" · ") + "\u2069")
    }

    /** One name for a title under all its ids. */
    fun name(type: String?, id: String): String = NachosIds.title(type, id) ?: "${NachosIds.kind(type) ?: type}:$id"

    fun preview(id: String, type: String, name: String, poster: String?, background: String? = null, logo: String? = null, year: String? = null) = MetaPreview(
        id = id, type = ContentType.fromString(type), rawType = type, name = name, poster = poster?.ifBlank { null }, posterShape = PosterShape.POSTER,
        background = background, logo = logo, description = null, releaseInfo = year, imdbRating = null, genres = emptyList()
    )

    /** [item] with what TMDB says about it, still opened by its own id. */
    fun complete(item: MetaPreview, card: MetaPreview?): MetaPreview = if (card == null) item else item.copy(
        name = card.name, poster = card.poster ?: item.poster, background = card.background ?: item.background,
        description = card.description ?: item.description, releaseInfo = card.releaseInfo ?: item.releaseInfo, released = card.released ?: item.released,
        imdbRating = card.imdbRating ?: item.imdbRating, voteCount = card.voteCount ?: item.voteCount,
        genres = card.genres.ifEmpty { item.genres }, imdbId = item.imdbId ?: card.imdbId, posterShape = PosterShape.POSTER
    )
}
