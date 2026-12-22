package com.nuvio.tv.nachos

/**
 * Nachos Home order and de-duplication, kept free of Android types so it can be unit tested.
 *
 *  - A content row whose titles mostly already appeared in rows above it is dropped
 *    (e.g. "Trending this week" right under "Top 100 today" once both are narrowed to the server).
 *  - In the rows that stay, titles already shown above are taken out, as long as the row keeps
 *    enough titles; ranked rows (Top 10) keep every title so their numbers stay right.
 *  - Collections that aren't pinned to the top are spread between the content rows
 *    (row, row, collection, row, collection, …) instead of piling up at the end;
 *    unless the owner gave each its place in the dashboard ([place]).
 */
object NachosHomeArrange {

    /** A row is dropped when at least this share of its titles were already shown above. */
    const val DROP_OVERLAP = 0.5

    /** Repeated titles are only taken out of a row that still keeps this many. */
    const val MIN_ROW_AFTER_DEDUPE = 8

    /** Rows before the first collection, then one collection after each [ROWS_BETWEEN] rows. */
    const val ROWS_BEFORE_FIRST = 2
    const val ROWS_BETWEEN = 1

    sealed class Kind {
        /** Not touched and not moved (live rows, placeholders still loading, pinned collections). */
        object Fixed : Kind()
        object Collection : Kind()
        /** A loaded content row with its title ids; [ranked] rows keep all their titles. */
        data class Content(val ids: List<String>, val ranked: Boolean) : Kind()
    }

    /**
     * @param kind tells what each row is.
     * @param withIds builds a copy of a content row that keeps only the given ids.
     * @param position each row's place in the owner's layout (null: not in it), when the owner placed the
     *   collections; collections without one are then left out.
     */
    fun <T> arrange(rows: List<T>, kind: (T) -> Kind, withIds: (T, Set<String>) -> T, position: ((T) -> Int?)? = null): List<T> {
        val seen = HashSet<String>()
        val pinnedTop = ArrayList<T>()
        val content = ArrayList<T>()
        val collections = ArrayList<T>()
        var leading = true
        for (row in rows) {
            when (val k = kind(row)) {
                is Kind.Collection -> collections += row
                is Kind.Fixed -> if (leading && content.isEmpty() && collections.isEmpty()) pinnedTop += row else content += row
                is Kind.Content -> {
                    leading = false
                    val ids = k.ids.distinct()
                    if (ids.isEmpty()) continue
                    val repeated = ids.count { it in seen }
                    if (!k.ranked && repeated.toDouble() / ids.size >= DROP_OVERLAP) continue
                    val fresh = ids.filterNot { it in seen }
                    val out = if (!k.ranked && repeated > 0 && fresh.size >= MIN_ROW_AFTER_DEDUPE) {
                        withIds(row, fresh.toSet())
                    } else row
                    seen += ids
                    content += out
                }
            }
        }
        if (position != null) return place(pinnedTop + content, collections, position)
        if (collections.isEmpty()) return pinnedTop + content
        val result = ArrayList<T>(rows.size)
        result += pinnedTop
        var nextCollection = 0
        content.forEachIndexed { index, row ->
            result += row
            val placed = index + 1
            val due = placed >= ROWS_BEFORE_FIRST && (placed - ROWS_BEFORE_FIRST) % ROWS_BETWEEN == 0
            if (due && nextCollection < collections.size) result += collections[nextCollection++]
        }
        while (nextCollection < collections.size) result += collections[nextCollection++]
        return result
    }

    /**
     * Each collection right after the nearest row above it in the owner's layout that is really on the
     * screen (a row can be missing: still loading, empty, or dropped as a repeat). Rows that aren't in
     * the layout, such as Continue Watching, keep their places.
     */
    private fun <T> place(rows: List<T>, collections: List<T>, position: (T) -> Int?): List<T> {
        val result = rows.toMutableList()
        collections.mapNotNull { c -> position(c)?.let { it to c } }.sortedBy { it.first }.forEach { (at, collection) ->
            val above = result.indexOfLast { row -> position(row)?.let { it < at } == true }
            val below = result.indexOfFirst { row -> position(row)?.let { it > at } == true }
            result.add(if (above >= 0) above + 1 else if (below >= 0) below else result.size, collection)
        }
        return result
    }
}
