package com.nuvio.tv.nachos

import java.text.Normalizer

/** Comparing what a person typed with a title's names, in Hebrew and English (the same rules as on Apple). */
object NachosTitleWords {
    private val ARTICLES = setOf("the", "a", "an")

    /** Points, quote marks, geresh and direction marks don't count; a doubled ו or י is one; no "the" in front. */
    fun words(text: String): List<String> {
        val kept = StringBuilder()
        for (c in Normalizer.normalize(text, Normalizer.Form.NFKD)) {
            when (c.code) {
                0x05BE -> kept.append(' ')
                in 0x0591..0x05C7, in 0x0300..0x036F, in 0x200B..0x200F, in 0x202A..0x202E, in 0x2066..0x2069 -> Unit
                0x05F3, 0x05F4, 0x27, 0x2018, 0x2019, 0x22, 0x201C, 0x201D, 0x60, 0xB4 -> Unit
                0x26 -> kept.append(" and ")
                else -> kept.append(if (c.isLetterOrDigit()) c.lowercaseChar() else ' ')
            }
        }
        val words = kept.toString().replace("וו", "ו").replace("יי", "י").split(' ').filter { it.isNotEmpty() }
        return if (words.size > 1 && words[0] in ARTICLES) words.drop(1) else words
    }

    /** Without the Hebrew "and" and then "the" in front, each only when enough of the word is left. */
    fun bare(word: String): String {
        var w = word
        if (w.length >= 4 && w[0] == 'ו') w = w.substring(1)
        if (w.length >= 4 && w[0] == 'ה') w = w.substring(1)
        return w
    }

    fun begins(typed: String, name: String): Boolean = name.startsWith(typed) || bare(name).startsWith(bare(typed))
    fun same(typed: List<String>, name: List<String>): Boolean =
        typed.isNotEmpty() && typed.size == name.size && typed.indices.all { bare(typed[it]) == bare(name[it]) }
}

/** The order of search results: section 4 of CONTRACT-v29, the same on every device. No network here. */
object NachosSearchRules {
    data class Title(val key: String, val series: Boolean, val names: List<String>, val tmdb: Long?, val imdb: String?, val year: Int?)

    /** A title TMDB's own search answered with, in its order. */
    data class Hit(val tmdb: Long, val series: Boolean, val names: List<String>, val year: Int?, val imdb: String? = null)

    data class Found(val title: Title, val rank: Int)

    const val SECTION = 60
    private const val BY_TMDB = 4
    private const val BY_SERVER = 5

    fun order(query: String, library: List<Title>, hits: List<Hit>, serverFound: Set<String> = emptySet()): List<Found> {
        val typed = NachosTitleWords.words(query)
        if (typed.isEmpty()) return emptyList()
        val cache = HashMap<String, List<String>>()
        fun words(name: String) = cache.getOrPut(name) { NachosTitleWords.words(name) }
        val byTmdb = HashMap<Pair<Boolean, Long>, Int>()
        hits.forEachIndexed { i, h -> byTmdb.putIfAbsent(h.series to h.tmdb, i) }
        val byImdb = HashMap<String, Int>()
        hits.forEachIndexed { i, h -> h.imdb?.let { byImdb.putIfAbsent(it, i) } }

        fun hitOf(t: Title): Int? {
            t.tmdb?.let { byTmdb[t.series to it] }?.let { return it }
            t.imdb?.let { byImdb[it] }?.let { return it }
            if (t.tmdb != null || t.imdb != null) return null
            return hits.indices.firstOrNull { i ->
                val h = hits[i]
                h.series == t.series && (h.year == null || t.year == null || kotlin.math.abs(h.year - t.year) <= 1) &&
                    t.names.any { mine -> words(mine).isNotEmpty() && h.names.any { words(it) == words(mine) } }
            }
        }

        class Placed(val title: Title, val rank: Int, val hit: Int, val first: String)
        val placed = library.mapNotNull { t ->
            val hit = hitOf(t)
            val names = (t.names + (hit?.let { hits[it].names }.orEmpty())).map(::words).filter { it.isNotEmpty() }
            val rank = nameRank(typed, names) ?: if (hit != null) BY_TMDB else if (t.key in serverFound) BY_SERVER else return@mapNotNull null
            Placed(t, rank, hit ?: Int.MAX_VALUE, t.names.firstOrNull()?.let(::words).orEmpty().joinToString(" "))
        }
        return placed.sortedWith(
            compareBy<Placed> { it.rank }
                .thenBy { if (it.rank == BY_TMDB) it.hit else 0 }
                .thenByDescending { it.title.year ?: Int.MIN_VALUE }
                .thenBy { it.first }.thenBy { it.title.key }
        ).map { Found(it.title, it.rank) }
    }

    private fun nameRank(typed: List<String>, names: List<List<String>>): Int? {
        if (names.any { NachosTitleWords.same(typed, it) }) return 0
        if (typed.size == 1 && typed[0].length < 3) return null
        if (names.any { name ->
                name.size >= typed.size && typed.indices.all { i ->
                    if (i == typed.lastIndex) NachosTitleWords.begins(typed[i], name[i]) else NachosTitleWords.bare(typed[i]) == NachosTitleWords.bare(name[i])
                }
            }) return 1
        fun allIn(words: List<String>) = typed.all { w -> words.any { NachosTitleWords.begins(w, it) } }
        if (names.any(::allIn)) return 2
        return if (allIn(names.flatten())) 3 else null
    }

    /** Shows go above the movies when their best title fits better. */
    fun showsFirst(found: List<Found>): Boolean {
        val movie = found.firstOrNull { !it.title.series }?.rank ?: Int.MAX_VALUE
        val show = found.firstOrNull { it.title.series }?.rank ?: Int.MAX_VALUE
        return show < movie
    }
}
