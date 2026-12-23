package com.nuvio.tv.nachos

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import java.util.concurrent.ConcurrentHashMap

/**
 * What the design writes on a poster, by title ("movie:tmdb:603"): the rating combined from several
 * platforms, genres and the day it came out. One place for every row of the app. Rows are made by many
 * sources, and each knew something else about a title ("Picked for you" knew no genre and no votes),
 * so the same film looked different from row to row.
 */
object NachosFacts {
    /** [rating] null: no platform has one. */
    data class Fact(val rating: Double?, val votes: Int?, val genres: List<Int>, val released: String?, val at: Long, val complete: Boolean)

    sealed interface Known {
        /** On its way: the poster is drawn without a rating, and once more when it's here. */
        data object Coming : Known
        /** Nobody can say (an older server, or no connection): what the row itself knows is used. */
        data object Nobody : Known
        data class Yes(val fact: Fact) : Known
    }

    private val states = ConcurrentHashMap<String, MutableState<Known>>()

    /** Set by [NachosTitleCards]: is told which titles are on the screen. */
    @Volatile internal var ask: ((title: String, complete: Boolean) -> Unit)? = null

    /** Read in a composition, only this title's card is drawn again when its facts come. */
    fun of(title: String?, complete: Boolean): Known {
        val asker = ask
        if (title == null || asker == null) return Known.Nobody
        var isNew = false
        val state = states.getOrPut(title) { isNew = true; mutableStateOf(Known.Coming) }
        val known = state.value
        if (isNew || known is Known.Yes && complete && !known.fact.complete || known == Known.Nobody) asker(title, complete)
        return known
    }

    internal fun set(facts: Map<String, Known>) {
        if (facts.isEmpty()) return
        // All of a row at once: one drawing, not one for each title.
        Snapshot.withMutableSnapshot {
            facts.forEach { (title, known) ->
                val state = states.getOrPut(title) { mutableStateOf(known) }
                if (state.value != known && !(known == Known.Nobody && state.value is Known.Yes)) state.value = known
            }
        }
    }

    internal fun clearForTests() { states.clear(); ask = null }
}
