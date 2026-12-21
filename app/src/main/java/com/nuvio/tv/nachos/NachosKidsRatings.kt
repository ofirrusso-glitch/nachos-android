package com.nuvio.tv.nachos

/** Nachos kids profiles: which age ratings and genres are for children (no Android parts, so it is unit tested). */
object NachosKidsRatings {
    /** US, UK, Israeli and international ratings meant for children (up to "PG" / "7"). */
    private val KIDS_RATINGS = setOf(
        "G", "PG", "TV-Y", "TV-Y7", "TV-Y7-FV", "TV-G", "TV-PG", "U", "UC", "ALL", "0", "3", "6", "7",
        "E", "C", "C8", "L", "AL", "TP", "FSK 0", "FSK 6", "PG-8", "8"
    )

    /** Ratings this list can judge as not for children (others, like local labels, are looked up on TMDB). */
    private val ADULT_RATINGS = setOf(
        "PG-13", "R", "NC-17", "TV-14", "TV-MA", "12", "13", "14", "15", "16", "17", "18", "12A", "M",
        "MA15+", "R18+", "NR", "UNRATED"
    )

    /** Children's genres (English and Hebrew names), for titles with no rating at all. */
    val KIDS_GENRES = listOf("Animation", "Family", "Kids", "Children", "אנימציה", "משפחה", "ילדים")

    private fun clean(r: String) = r.trim().uppercase().removePrefix("RATED ").trim()

    fun known(ageRating: String): Boolean {
        val r = clean(ageRating)
        return r in KIDS_RATINGS || r.removeSuffix("+") in KIDS_RATINGS || r in ADULT_RATINGS || r.removeSuffix("+") in ADULT_RATINGS
    }

    fun allows(ageRating: String?): Boolean {
        val r = ageRating?.let(::clean)?.takeIf { it.isNotEmpty() } ?: return false
        return r in KIDS_RATINGS || r.removeSuffix("+") in KIDS_RATINGS
    }

    fun kidsGenre(genres: List<String>): Boolean = genres.any { g -> KIDS_GENRES.any { g.contains(it, ignoreCase = true) } }
}
