package com.nuvio.tv.nachos

import org.json.JSONArray
import org.json.JSONObject

/**
 * The Home screen the owner published in the dashboard (Home tab): which rows, in what order,
 * with what names and contents. Every app shows the same one; personal rows (Continue Watching,
 * For you, Because you watched) stay personal. Null layout: the built-in Home.
 */
data class NachosHomeLayout(
    val version: String,
    val rows: List<RowSpec>,
    /**
     * Where the collections stand, when the owner placed them (the visible ones; empty = all hidden).
     * Null: the owner never placed any, so they are spread between the rows as always.
     */
    val collections: List<PlacedCollection>? = null
) {
    /** [id]: a collection's id in the app; [position]: its place among all the layout's rows. */
    data class PlacedCollection(val id: String, val title: String?, val position: Int, val names: Map<String, String> = emptyMap()) {
        /** The owner's name for it on Home in [language]; null: the collection's own. */
        fun titleIn(language: String): String? = names[language] ?: title
    }


    sealed interface Content {
        /** One of the app's built-in rows (for_you, because_you_watched, top100_movies …). */
        data class Builtin(val id: String) : Content
        /** A TMDB list: a path such as "movie/popular" or "discover/tv" with its query. */
        data class Tmdb(val series: Boolean, val path: String, val params: Map<String, String>) : Content
        /** What was added to the media server(s) most recently. */
        data class Recent(val series: Boolean) : Content
        /** Titles picked by hand, in this order. */
        data class Custom(val items: List<Pair<Boolean, Int>>) : Content
    }

    data class RowSpec(val key: String, val title: String?, val content: Content, val position: Int = 0, val names: Map<String, String> = emptyMap(),
        /** Marked as a Top 10 in the dashboard: its cards show their places. */
        val ranked: Boolean = false) {
        /** The owner's name for the row in [language]; null: the app's own (built-in rows). */
        fun titleIn(language: String): String? = names[language] ?: title

        /** Stable row id in the app (the built-in id for built-in rows). */
        val id: String get() = (content as? Content.Builtin)?.id ?: "layout_$key"
        val series: Boolean get() = when (content) {
            is Content.Builtin -> content.id.endsWith("series") || content.id == "on_the_air"
            is Content.Tmdb -> content.series
            is Content.Recent -> content.series
            is Content.Custom -> content.items.isNotEmpty() && content.items.all { it.first }
        }
    }

    companion object {
        private val KEY = Regex("^[A-Za-z0-9_-]{1,40}$")
        private val PATH = Regex("^(discover/(movie|tv)|trending/(movie|tv)/(day|week)|movie/(popular|top_rated|now_playing|upcoming)|tv/(popular|top_rated|on_the_air|airing_today))$")
        private val PARAM = Regex("^[a-z_.]{1,40}$")

        /** The published layout from the app settings JSON (only the visible rows); null when there's none. */
        fun parse(json: String?): NachosHomeLayout? {
            if (json.isNullOrBlank() || json == "null") return null
            return runCatching {
                val o = JSONObject(json)
                val rows = o.optJSONArray("rows") ?: return null
                val all = (0 until rows.length()).mapNotNull { i -> rows.optJSONObject(i)?.let { i to it } }
                val specs = all.mapNotNull { (i, r) -> row(r)?.copy(position = i) }
                val placed = all.filter { it.second.optString("type") == "collection" }
                NachosHomeLayout(o.optString("version"), specs.take(40),
                    if (placed.isEmpty()) null else placed.mapNotNull { (i, r) -> collection(i, r) }.distinctBy { it.id })
            }.getOrNull()
        }

        /** "builtin:services" is one of the app's own; anything else is the owner's (see NachosCollections). */
        private fun collection(position: Int, r: JSONObject): PlacedCollection? {
            if (r.optBoolean("hidden")) return null
            val id = r.optString("id").trim().takeIf { it.isNotEmpty() && it.length <= 200 } ?: return null
            val appId = if (id.startsWith(BUILT_IN)) NachosCollections.ID_PREFIX + id.removePrefix(BUILT_IN)
                else NachosCollections.OWNER_PREFIX + id
            return PlacedCollection(appId, NachosWords.clean(r, "title", 80), position, NachosWords.byLanguage(r, "titles", 80))
        }

        private const val BUILT_IN = "builtin:"

        private fun row(r: JSONObject?): RowSpec? {
            if (r == null || r.optBoolean("hidden")) return null
            val key = r.optString("key").takeIf { KEY.matches(it) } ?: return null
            val title = NachosWords.clean(r, "title", 80)
            val media = r.optString("media")
            val series = media == "tv" || media == "series"
            val content: Content = when (r.optString("type")) {
                "builtin" -> Content.Builtin(r.optString("id").takeIf { KEY.matches(it) } ?: return null)
                "tmdb" -> {
                    val path = r.optString("path").takeIf { PATH.matches(it) } ?: return null
                    Content.Tmdb(path.contains("tv"), path, params(r.optJSONObject("params")))
                }
                "genre" -> {
                    val genre = r.optInt("genre").takeIf { it > 0 } ?: return null
                    Content.Tmdb(series, if (series) "discover/tv" else "discover/movie",
                        mapOf("with_genres" to genre.toString(), "sort_by" to "popularity.desc"))
                }
                "network" -> {
                    val network = r.optInt("network").takeIf { it > 0 } ?: return null
                    Content.Tmdb(true, "discover/tv", mapOf("with_networks" to network.toString(), "sort_by" to "popularity.desc"))
                }
                "company" -> {
                    val company = r.optInt("company").takeIf { it > 0 } ?: return null
                    Content.Tmdb(series, if (series) "discover/tv" else "discover/movie",
                        mapOf("with_companies" to company.toString(), "sort_by" to "popularity.desc"))
                }
                "recent" -> Content.Recent(series)
                "custom" -> {
                    val items = r.optJSONArray("items") ?: JSONArray()
                    Content.Custom((0 until items.length()).mapNotNull { i ->
                        val it = items.optJSONObject(i) ?: return@mapNotNull null
                        val id = it.optInt("id").takeIf { n -> n > 0 } ?: return@mapNotNull null
                        val m = it.optString("media")
                        (m == "tv" || m == "series") to id
                    }.take(100))
                }
                else -> return null
            }
            return RowSpec(key, title, content, names = NachosWords.byLanguage(r, "titles", 80), ranked = r.optBoolean("ranked"))
        }

        private fun params(o: JSONObject?): Map<String, String> {
            if (o == null) return emptyMap()
            return o.keys().asSequence().filter { PARAM.matches(it) && it != "api_key" }
                .associateWith { o.optString(it).take(120) }
        }
    }
}
