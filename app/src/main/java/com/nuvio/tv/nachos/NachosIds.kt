package com.nuvio.tv.nachos

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Which of the app's ids are the same title. One film can be "tmdb:603" (opened from a collection),
 * "tt0133093" (from an add-on) or the media server's own id, and where it was stopped was looked up by
 * the exact id it had been played with. What the app learns about ids is kept here, so the same film
 * goes on from the same place however it was opened, and once in Continue Watching.
 *
 * A title is "movie:tmdb:603" or "series:tmdb:1396"; the ids are only ever added to.
 */
object NachosIds {
    private val titleOf = ConcurrentHashMap<String, String>() // "movie|tt0133093" → "movie:tmdb:603"
    private val mutableVersion = MutableStateFlow(0)

    /** Goes up when something new was learned that joins two ids. */
    val version: StateFlow<Int> = mutableVersion

    fun kind(type: String?): String? = when (type?.lowercase()) {
        "movie", "film" -> "movie"
        "series", "tv", "show" -> "series"
        else -> null
    }

    fun learn(kind: String, id: String, tmdb: Int) {
        if (tmdb <= 0 || id.isBlank() || id.startsWith("tmdb:")) return
        if (titleOf.put("$kind|$id", "$kind:tmdb:$tmdb") == null) mutableVersion.value += 1
    }

    /** The shared name of a title this app calls [id], or null when its TMDB number isn't known (yet). */
    fun title(type: String?, id: String): String? {
        val kind = kind(type) ?: return null
        NachosTitleId.of(id)?.tmdb?.let { if (id.startsWith("tmdb:")) return "$kind:tmdb:$it" }
        return titleOf["$kind|$id"]
    }

    /** Is an entry kept under [entryId] about the title that is being asked for as [wanted]? */
    fun same(wanted: String, entryId: String, entryType: String?): Boolean {
        if (wanted == entryId) return true
        val entry = title(entryType, entryId) ?: return false
        return entry == title(entryType, wanted)
    }

    /** [id] and every other name known for the same title, for lists that are compared by id. */
    fun allNames(type: String?, id: String): Set<String> {
        val title = title(type, id) ?: return setOf(id)
        val kind = kind(type)
        val names = titleOf.entries.filter { it.value == title }.mapTo(HashSet()) { it.key.removePrefix("$kind|") }
        names += "tmdb:" + title.substringAfterLast(':')
        names += id
        return names
    }

    fun export(): Map<String, String> = HashMap(titleOf)

    fun load(saved: Map<String, String>) {
        saved.forEach { (k, v) -> titleOf.putIfAbsent(k, v) }
        if (saved.isNotEmpty()) mutableVersion.value += 1
    }

    internal fun clearForTests() { titleOf.clear() }
}
