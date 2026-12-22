package com.nuvio.tv.nachos

import com.nuvio.tv.domain.model.Subtitle

/**
 * The decisions about subtitles that need no player and no network, so they can be tested on their
 * own: what may be shown without asking, which one comes next, and when a choice is worth keeping.
 */
object NachosSubtitleRules {

    /**
     * May this subtitle be shown on its own, without the person choosing it? Hebrew ones only when they
     * belong to this very file: the media server's own, or one the backend checked. (Null from the
     * backend = an older backend that doesn't check; its list is used as before.)
     */
    fun mayShowUnasked(subtitle: Subtitle, hebrew: Boolean): Boolean = when {
        subtitle.isStreamProvided -> true
        subtitle.suitable != null -> subtitle.suitable
        subtitle.id.startsWith(NachosSubtitles.ID_PREFIX) -> true
        else -> !hebrew
    }

    private val HEBREW_NAME = Regex("(?i)(^|[^a-z])(he|heb|hebrew|iw)([^a-z]|$)")
    private val SIGNS_NAME = Regex("(?i)(^|[^a-z])(forced|signs?|songs?)([^a-z]|$)")

    /**
     * Is a track inside the video Hebrew? By its language, or, since files often leave that empty or
     * "und", by its name in either language ("Hebrew", "Heb SRT", "עברית"), whatever language the app
     * itself is in. A track that says it is another language isn't Hebrew because of its name.
     */
    fun isHebrewTrack(language: String?, name: String?, matches: (String, String) -> Boolean): Boolean {
        val code = language?.trim().orEmpty()
        if (code.isNotEmpty() && matches(code, "he")) return true
        val unknown = code.isEmpty() || code.lowercase() in setOf("und", "unk", "unknown", "mis", "mul", "zxx", "qaa")
        return unknown && name != null && (name.contains("עברית") || HEBREW_NAME.containsMatchIn(name))
    }

    /** Only signs, songs or foreign lines: not a subtitle to watch with. */
    fun isPartial(name: String?): Boolean = name != null && (SIGNS_NAME.containsMatchIn(name) || name.contains("כפוי"))

    /** Where one of the backend's subtitles is from, by its id ("nachos:wz:123"): for the owner's numbers. */
    fun providerOf(id: String): String = when (id.removePrefix(NachosSubtitles.ID_PREFIX).substringBefore(':')) {
        "os" -> "OpenSubtitles"
        "subdl" -> "SubDL"
        "wz" -> "Wizdom"
        "kt" -> "Ktuvit"
        "sz" -> "SubsZone"
        "tg" -> "Telegram"
        "ai" -> "Nachos AI"
        else -> "Nachos"
    }

    /** "Try another": the next one of the list not shown yet, or null when all of them were. */
    fun next(list: List<Subtitle>, currentId: String?, tried: Set<String>): Subtitle? =
        list.firstOrNull { it.id != currentId && it.id !in tried }

    /**
     * Follows the subtitle the person chose, to keep only the last one. Every new choice forgets the
     * one before it; [keep] gives the last one, and only once it was watched long enough.
     */
    class Chosen {
        data class Pick(val subtitle: Subtitle, val filename: String?, val lookup: NachosSubtitles.Lookup?)

        private var pick: Pick? = null
        private var watchedMs = 0L

        /** Null: the person turned subtitles off, or took one from inside the video. */
        fun choose(next: Pick?) {
            pick = next
            watchedMs = 0L
        }

        /** Time really watched with [showing] on the screen. */
        fun watched(ms: Long, showing: String?) {
            if (pick != null && pick?.subtitle?.id == showing) watchedMs += ms
        }

        /** At the end of the video: the one to remember, if any. Given once. */
        fun keep(): Pick? {
            val result = pick?.takeIf { watchedMs >= GOOD_AFTER_MS }
            choose(null)
            return result
        }
    }

    const val GOOD_AFTER_MS = 60_000L
}
