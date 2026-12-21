package com.nuvio.tv.nachos

import android.content.Context
import android.util.Log
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Nachos: public MDBList lists (award winners by category, festivals, themes) for collections TMDB
 * can't fill, with the owner's key from the dashboard. Endpoints as used by MDBList's own API
 * clients: GET /lists/search?query= (lists by name) and GET /lists/{id}/items.
 *
 * The free key has a daily limit shared by every TV, so found lists are remembered on the device
 * and a list's titles are kept for 12 hours.
 */
object NachosMdbList {
    private const val TAG = "NachosMdbList"
    private const val BASE = "https://api.mdblist.com"
    private const val ITEMS_TTL_MS = 12 * 60 * 60 * 1000L
    private const val NOT_FOUND_TTL_MS = 3 * 24 * 60 * 60 * 1000L

    val enabled: Boolean get() = NachosKeys.mdbList.isNotBlank()

    /**
     * The best-liked public list whose name has every word of [mustHave] (and none of [mustNotHave]),
     * of [kind] ("movie" or "show"), with at least [minItems] titles. Null when none.
     */
    suspend fun findList(
        context: Context,
        query: String,
        kind: String,
        mustHave: List<String>,
        mustNotHave: List<String> = emptyList(),
        minItems: Int = 5
    ): Long? = withContext(Dispatchers.IO) {
        if (!enabled) return@withContext null
        val prefs = context.getSharedPreferences("nachos_mdblist", Context.MODE_PRIVATE)
        val key = "find|$query|$kind|${mustHave.joinToString(",")}|${mustNotHave.joinToString(",")}"
        prefs.getString(key, null)?.split('|')?.let { (id, at) ->
            val found = id.toLongOrNull() ?: 0L
            if (found > 0) return@withContext found
            if (System.currentTimeMillis() - (at.toLongOrNull() ?: 0L) < NOT_FOUND_TTL_MS) return@withContext null
        }
        val body = get("/lists/search?query=${enc(query)}") ?: return@withContext null
        val arr = runCatching { JSONArray(body) }.getOrNull()
            ?: runCatching { JSONObject(body).optJSONArray("lists") }.getOrNull()
            ?: return@withContext null
        val best = (0 until arr.length()).map { arr.getJSONObject(it) }
            .filter { l ->
                val name = l.optString("name").lowercase()
                val type = l.optString("mediatype").lowercase()
                mustHave.all { name.contains(it.lowercase()) } && mustNotHave.none { name.contains(it.lowercase()) } &&
                    (type.isBlank() || type == kind || (kind == "show" && type in setOf("series", "tv"))) &&
                    l.optInt("items", minItems) >= minItems && !l.optBoolean("private", false)
            }
            .maxByOrNull { it.optInt("likes", 0) }
        val id = best?.optLong("id", 0L)?.takeIf { it > 0 }
        prefs.edit().putString(key, "${id ?: 0}|${System.currentTimeMillis()}").apply()
        id
    }

    /** The list's titles of [kind] ("movie" or "show"), in the list's own order. */
    suspend fun items(context: Context, listId: Long, kind: String): List<MetaPreview> = withContext(Dispatchers.IO) {
        if (!enabled) return@withContext emptyList()
        val dir = File(context.cacheDir, "nachos_mdblist").apply { mkdirs() }
        val file = File(dir, "$listId.json")
        val body = file.takeIf { it.exists() && System.currentTimeMillis() - it.lastModified() < ITEMS_TTL_MS }?.readText()
            ?: get("/lists/$listId/items?limit=1000&append_to_response=poster,description")?.also { runCatching { file.writeText(it) } }
            ?: file.takeIf { it.exists() }?.readText()
            ?: return@withContext emptyList()
        parse(body, kind)
    }

    private fun parse(body: String, kind: String): List<MetaPreview> = runCatching {
        val rows = ArrayList<Pair<JSONObject, String?>>()
        val trimmed = body.trimStart()
        if (trimmed.startsWith("[")) {
            val arr = JSONArray(trimmed)
            for (i in 0 until arr.length()) rows += arr.getJSONObject(i) to null
        } else {
            val obj = JSONObject(trimmed)
            obj.optJSONArray("items")?.let { a -> for (i in 0 until a.length()) rows += a.getJSONObject(i) to null }
            obj.optJSONArray("movies")?.let { a -> for (i in 0 until a.length()) rows += a.getJSONObject(i) to "movie" }
            obj.optJSONArray("shows")?.let { a -> for (i in 0 until a.length()) rows += a.getJSONObject(i) to "show" }
        }
        rows.mapNotNull { (row, bucket) ->
            val type = when (row.optString("mediatype").lowercase().ifBlank { bucket.orEmpty() }) {
                "movie" -> "movie"
                "show", "series", "tv" -> "show"
                else -> return@mapNotNull null
            }
            if (type != kind) return@mapNotNull null
            val series = type == "show"
            val ids = row.optJSONObject("ids")
            val imdb = (row.optString("imdb_id").ifBlank { ids?.optString("imdb").orEmpty() }).takeIf { it.startsWith("tt") }
            val tmdb = row.optLong("id", 0L).takeIf { it > 0 } ?: ids?.optLong("tmdb", 0L)?.takeIf { it > 0 }
            val id = imdb ?: tmdb?.let { "tmdb:$it" } ?: return@mapNotNull null
            val title = row.optString("title").ifBlank { row.optString("name") }.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val poster = row.optString("poster").takeIf { it.isNotBlank() }?.let { p ->
                when {
                    p.startsWith("https://") || p.startsWith("http://") -> p
                    p.startsWith("/") -> "https://image.tmdb.org/t/p/w500$p"
                    else -> null
                }
            }
            val year = row.optInt("release_year", 0).takeIf { it > 0 }?.toString()
            MetaPreview(
                id = id,
                type = if (series) ContentType.SERIES else ContentType.MOVIE,
                rawType = if (series) "series" else "movie",
                name = title,
                poster = poster,
                posterShape = PosterShape.POSTER,
                background = null,
                logo = null,
                description = row.optString("description").takeIf { it.isNotBlank() },
                releaseInfo = year,
                imdbRating = null,
                genres = emptyList(),
                imdbId = imdb
            )
        }.distinctBy { it.id }
    }.getOrElse {
        Log.w(TAG, "List not read: ${it.javaClass.simpleName}")
        emptyList()
    }

    private fun get(path: String): String? {
        val sep = if (path.contains('?')) '&' else '?'
        val c = URL("$BASE$path${sep}apikey=${enc(NachosKeys.mdbList)}").openConnection() as HttpURLConnection
        return try {
            c.connectTimeout = 8_000
            c.readTimeout = 15_000
            c.setRequestProperty("Accept", "application/json")
            if (c.responseCode != 200) {
                Log.w(TAG, "MDBList answered ${c.responseCode}")
                null
            } else c.inputStream.bufferedReader().use { it.readText() }
        } catch (e: Exception) {
            Log.w(TAG, "MDBList not reached: ${e.javaClass.simpleName}")
            null
        } finally {
            c.disconnect()
        }
    }

    private fun enc(v: String) = URLEncoder.encode(v, "UTF-8").replace("+", "%20")
}
