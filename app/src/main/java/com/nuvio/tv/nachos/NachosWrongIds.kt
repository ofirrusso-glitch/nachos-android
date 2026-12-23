package com.nuvio.tv.nachos

import com.nuvio.tv.core.tracking.TrackingExternalIds
import com.nuvio.tv.data.mediaserver.ServerMediaKind
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject

/**
 * Titles the media server gave another title's number. Israel's "The Next Star" (2013, TMDB 99407) was
 * listed on the server as the Canadian show of that name (2008, TMDB 7969): looking for it by number
 * said it isn't there, and opening it from the server showed the wrong show.
 *
 * The server's own name and year give it away: the title whose number it carries came out in another
 * year. Only then, and only when a title with this very name and year exists, is the number replaced:
 * here, for everything the app does with the item (search, page, rating, poster, history). Nothing is
 * changed on the server.
 */
object NachosWrongIds {
    private val right = ConcurrentHashMap<String, Long>() // "series:7969:2013" → 99407
    private val mutableVersion = MutableStateFlow(0)
    @Volatile private var file: File? = null

    /** Goes up when another wrong number was found. */
    val version: StateFlow<Int> = mutableVersion

    fun load(from: File) {
        file = from
        runCatching {
            if (!from.exists()) return
            val j = JSONObject(from.readText())
            j.keys().forEach { right[it] = j.getLong(it) }
        }
    }

    private fun claim(ids: TrackingExternalIds): String? = ids.tmdb?.toString() ?: ids.imdb
    private fun key(kind: ServerMediaKind, claim: String, year: Int) = "${kind.contentType}:$claim:$year"

    /** The ids to use for a server's item that carries [ids] and came out in [year]. */
    fun corrected(kind: ServerMediaKind?, ids: TrackingExternalIds, year: Int?): TrackingExternalIds {
        if (right.isEmpty() || kind == null || year == null) return ids
        val tmdb = right[key(kind, claim(ids) ?: return ids, year)] ?: return ids
        // Every other number came with the wrong one.
        return TrackingExternalIds(tmdb = tmdb)
    }

    fun isRight(kind: ServerMediaKind, tmdb: Long): Boolean = right.any { (k, v) -> v == tmdb && k.startsWith(kind.contentType + ":") }

    fun learn(kind: ServerMediaKind, ids: TrackingExternalIds, year: Int, tmdb: Long) {
        if (tmdb == ids.tmdb || right.put(key(kind, claim(ids) ?: return, year), tmdb) == tmdb) return
        runCatching { file?.writeText(JSONObject(right as Map<*, *>).toString()) }
        mutableVersion.value += 1
    }

    /**
     * Does the number an item carries belong to something else? [claimed]: the year of the title that has
     * this number. A year apart is a premiere abroad or at a festival; two or more is another title.
     */
    fun isWrong(claimed: Int?, itemYear: Int?): Boolean = claimed != null && itemYear != null && kotlin.math.abs(claimed - itemYear) >= 2

    internal fun clearForTests() { right.clear(); file = null }
}
