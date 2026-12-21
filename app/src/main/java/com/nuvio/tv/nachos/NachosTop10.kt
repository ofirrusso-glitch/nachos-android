package com.nuvio.tv.nachos

import android.util.Log
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Nachos: Netflix's own weekly Top 10 (the official global lists Netflix publishes every Tuesday at
 * top10.netflix.com, as a TSV file), matched to TMDB titles. Used at the start of the Netflix
 * collection's Movies and Shows. Other services publish no such list; their collections start with
 * TMDB's most popular titles this week instead.
 */
object NachosTop10 {
    private const val TAG = "NachosTop10"
    private const val URL_GLOBAL = "https://www.netflix.com/tudum/top10/data/all-weeks-global.tsv"
    private const val KEEP_MS = 12 * 3_600_000L
    private val lock = Mutex()
    @Volatile private var loadedAt = 0L
    @Volatile private var movies: List<String> = emptyList()
    @Volatile private var shows: List<String> = emptyList()
    private class Found(val preview: MetaPreview?)
    private val previews = java.util.concurrent.ConcurrentHashMap<String, Found>()

    /** This week's Netflix Top 10 films or shows ([series]) as TMDB titles in [language], best first. */
    suspend fun netflix(series: Boolean, language: String): List<MetaPreview> = withContext(Dispatchers.IO) {
        lock.withLock { if (System.currentTimeMillis() - loadedAt > KEEP_MS) load() }
        val names = if (series) shows else movies
        names.mapNotNull { name -> previews.getOrPut("$series|$language|$name") { Found(find(name, series, language)) }.preview }
    }

    private fun load() {
        val c = URL(URL_GLOBAL).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 8_000
            c.readTimeout = 20_000
            if (c.responseCode != 200) return
            data class Row(val week: String, val films: Boolean, val title: String, val views: Double)
            val rows = ArrayList<Row>()
            c.inputStream.bufferedReader().useLines { lines ->
                val it = lines.iterator()
                if (!it.hasNext()) return@useLines
                val head = it.next().split('\t')
                val iWeek = head.indexOf("week")
                val iCat = head.indexOf("category")
                val iTitle = head.indexOf("show_title")
                val iViews = head.indexOf("weekly_views").takeIf { it >= 0 } ?: head.indexOf("weekly_hours_viewed")
                if (iWeek < 0 || iCat < 0 || iTitle < 0) return@useLines
                var newest = ""
                while (it.hasNext()) {
                    val f = it.next().split('\t')
                    val week = f.getOrNull(iWeek) ?: continue
                    if (week < newest) continue
                    if (week > newest) { newest = week; rows.clear() }
                    val cat = f.getOrNull(iCat).orEmpty()
                    rows += Row(week, cat.startsWith("Films"), f.getOrNull(iTitle).orEmpty(), f.getOrNull(iViews)?.toDoubleOrNull() ?: 0.0)
                }
            }
            fun top(films: Boolean) = rows.filter { it.films == films && it.title.isNotBlank() }
                .sortedByDescending { it.views }.map { it.title }.distinct().take(10)
            movies = top(true)
            shows = top(false)
            loadedAt = System.currentTimeMillis()
        } catch (e: Exception) {
            Log.w(TAG, "Top 10 not loaded: ${e.javaClass.simpleName}")
        } finally {
            c.disconnect()
        }
    }

    private fun find(name: String, series: Boolean, language: String): MetaPreview? = runCatching {
        val kind = if (series) "tv" else "movie"
        val url = "https://api.themoviedb.org/3/search/$kind?api_key=${enc(NachosKeys.tmdb)}&query=${enc(name)}&language=${enc(language)}"
        val c = URL(url).openConnection() as HttpURLConnection
        val json = try {
            c.connectTimeout = 6_000
            c.readTimeout = 8_000
            if (c.responseCode != 200) return@runCatching null
            JSONObject(c.inputStream.bufferedReader().use { it.readText() })
        } finally {
            c.disconnect()
        }
        val r = json.optJSONArray("results")?.optJSONObject(0) ?: return@runCatching null
        val title = (r.optString(if (series) "name" else "title").ifBlank { name })
        val date = r.optString(if (series) "first_air_date" else "release_date")
        MetaPreview(
            id = "tmdb:${r.optInt("id")}",
            type = if (series) ContentType.SERIES else ContentType.MOVIE,
            rawType = if (series) "series" else "movie",
            name = title,
            poster = r.optString("poster_path").takeIf { it.startsWith("/") }?.let { "https://image.tmdb.org/t/p/w500$it" },
            posterShape = PosterShape.POSTER,
            background = r.optString("backdrop_path").takeIf { it.startsWith("/") }?.let { "https://image.tmdb.org/t/p/w1280$it" },
            logo = null,
            description = r.optString("overview").takeIf { it.isNotBlank() },
            releaseInfo = date.take(4).takeIf { it.length == 4 },
            imdbRating = r.optDouble("vote_average").takeIf { !it.isNaN() }?.toFloat(),
            genres = emptyList()
        )
    }.getOrNull()

    private fun enc(v: String) = URLEncoder.encode(v, "UTF-8")
}
