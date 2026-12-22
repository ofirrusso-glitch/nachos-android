package com.nuvio.tv.nachos

/** TMDB's genres in the words the posters use: one short name each, in both languages. */
object NachosGenres {
    private val names: Map<Int, Pair<String, String>> = linkedMapOf(
        28 to ("אקשן" to "Action"), 12 to ("הרפתקאות" to "Adventure"), 16 to ("אנימציה" to "Animation"), 35 to ("קומדיה" to "Comedy"),
        80 to ("פשע" to "Crime"), 99 to ("תיעודי" to "Documentary"), 18 to ("דרמה" to "Drama"), 10751 to ("משפחה" to "Family"),
        14 to ("פנטזיה" to "Fantasy"), 36 to ("היסטוריה" to "History"), 27 to ("אימה" to "Horror"), 10402 to ("מוזיקה" to "Music"),
        9648 to ("מסתורין" to "Mystery"), 10749 to ("רומנטיקה" to "Romance"), 878 to ("מדע בדיוני" to "Sci-Fi"), 10770 to ("סרט טלוויזיה" to "TV Movie"),
        53 to ("מתח" to "Thriller"), 10752 to ("מלחמה" to "War"), 37 to ("מערבון" to "Western"), 10759 to ("אקשן" to "Action"),
        10762 to ("ילדים" to "Kids"), 10763 to ("חדשות" to "News"), 10764 to ("ריאליטי" to "Reality"), 10765 to ("מדע בדיוני" to "Sci-Fi"),
        10766 to ("אופרת סבון" to "Soap"), 10767 to ("אירוח" to "Talk"), 10768 to ("מלחמה ופוליטיקה" to "Politics")
    )
    // What TMDB, Jellyfin and add-ons call them besides.
    private val also = mapOf(
        "science fiction" to 878, "sci fi" to 878, "scifi" to 878, "action & adventure" to 10759, "action and adventure" to 10759, "sci-fi & fantasy" to 10765,
        "science fiction & fantasy" to 10765, "war & politics" to 10768, "reality-tv" to 10764, "reality tv" to 10764, "talk show" to 10767, "talk-show" to 10767,
        "children" to 10762, "suspense" to 53, "musical" to 10402, "אקשן והרפתקאות" to 10759, "מדע בדיוני ופנטזיה" to 10765, "מסתורי" to 9648, "מותחן" to 53,
        "היסטורי" to 36, "מוסיקה" to 10402, "רומנטי" to 10749, "דוקומנטרי" to 99, "מלחמה ופוליטיקה" to 10768
    )
    private val byName: Map<String, Int> = HashMap(also).apply { names.forEach { (id, n) -> putIfAbsent(n.first, id); putIfAbsent(n.second.lowercase(), id) } }

    fun name(id: Int?, hebrew: Boolean): String? = names[id]?.let { if (hebrew) it.first else it.second }

    fun names(ids: List<Int>?, hebrew: Boolean): List<String> = ids.orEmpty().mapNotNull { name(it, hebrew) }.distinct()

    /** The poster's word for a title's first genre, whatever language it came in; "" when it isn't one of these. */
    fun first(genres: List<String>, hebrew: Boolean): String = name(genres.firstOrNull()?.trim()?.lowercase()?.let(byName::get), hebrew).orEmpty()
}
