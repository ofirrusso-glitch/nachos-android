package com.nuvio.tv.nachos

import android.content.Context
import android.util.Log
import coil3.intercept.Interceptor
import coil3.request.ErrorResult
import coil3.request.ImageResult
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * Posters in Hebrew while the app is in Hebrew. BetterPosters (btttr.cc) has no Hebrew ones: Hebrew
 * isn't among its languages. So for every BetterPosters picture the app is about to load, TMDB is
 * asked for a poster marked as Hebrew. A title that has one shows it; every other title keeps its
 * BetterPosters poster, exactly as in English. It works on the picture's address, so all the screens
 * (Home, collections, title pages, search, library) show the same one.
 */
class NachosHebrewPosters(context: Context) : Interceptor {
    private val prefs = context.applicationContext.getSharedPreferences("nachos_hebrew_posters", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val asking = ConcurrentHashMap<String, Deferred<String?>>()
    private val few = Semaphore(4)

    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        if (nachosAppLanguage() != "he") return chain.proceed()
        val title = titleOf(chain.request.data.toString()) ?: return chain.proceed()
        val poster = posterFor(title) ?: return chain.proceed()
        val result = chain.withRequest(chain.request.newBuilder().data(IMAGES + poster).build()).proceed()
        return if (result is ErrorResult) chain.proceed() else result
    }

    /** The Hebrew poster's path, or null for none (or not known in time: then it's there the next time). */
    private suspend fun posterFor(title: Title): String? {
        val known = prefs.getString(title.key, null)
        if (known != null) {
            if (known.startsWith("/")) return known
            // "None" is asked again after a while: people add Hebrew posters to TMDB all the time.
            if (System.currentTimeMillis() - (known.toLongOrNull() ?: 0L) < NONE_FOR_MS) return null
        }
        if (NachosKeys.tmdb.isBlank()) return null
        val job = asking.getOrPut(title.key) {
            scope.async {
                try {
                    few.withPermit { ask(title) }.also { path ->
                        prefs.edit().putString(title.key, path ?: System.currentTimeMillis().toString()).apply()
                    }
                } catch (e: Exception) {
                    Log.d(TAG, "Hebrew poster not looked up: ${e.javaClass.simpleName}")
                    null
                } finally {
                    asking.remove(title.key)
                }
            }
        }
        return withTimeoutOrNull(WAIT_MS) { job.await() }
    }

    private fun ask(title: Title): String? {
        val (kind, id) = if (title.imdb == null) title.kind to title.tmdb else {
            val found = get("find/${title.imdb}", "external_source=imdb_id")
            val movie = found.optJSONArray("movie_results")?.optJSONObject(0)
            val show = found.optJSONArray("tv_results")?.optJSONObject(0)
            when {
                movie != null -> "movie" to movie.optInt("id")
                show != null -> "tv" to show.optInt("id")
                else -> return null
            }
        }
        if (id <= 0) return null
        return hebrewPoster(get("$kind/$id/images", "include_image_language=he"))
    }

    private fun get(path: String, query: String): JSONObject {
        val key = URLEncoder.encode(NachosKeys.tmdb, "UTF-8")
        val c = URL("https://api.themoviedb.org/3/$path?api_key=$key&$query").openConnection() as HttpURLConnection
        c.connectTimeout = 5_000
        c.readTimeout = 6_000
        try {
            if (c.responseCode == 404) return JSONObject()
            if (c.responseCode != 200) throw java.io.IOException("HTTP ${c.responseCode}")
            return JSONObject(c.inputStream.bufferedReader().use { it.readText() })
        } finally {
            c.disconnect()
        }
    }

    /** A title by its IMDb id, or by its TMDB id and kind. */
    data class Title(val imdb: String?, val kind: String = "", val tmdb: Int = 0) {
        val key: String get() = imdb ?: "$kind:$tmdb"
    }

    companion object {
        private const val TAG = "NachosHebrewPosters"
        private const val IMAGES = "https://image.tmdb.org/t/p/w500"
        private const val WAIT_MS = 2_500L
        private const val NONE_FOR_MS = 14L * 24 * 60 * 60 * 1000
        private val BETTER_POSTERS = Regex("^https?://(?:[a-z0-9-]+\\.)?btttr\\.cc/.*?/(?:(tt\\d{5,10})|(movie|series|tv)-(\\d{1,9}))\\.(?:jpe?g|png|webp)(?:[?#].*)?$")

        /** The title of a BetterPosters address; null for every other picture. */
        fun titleOf(url: String): Title? {
            if ("btttr.cc/" !in url) return null
            val m = BETTER_POSTERS.find(url) ?: return null
            val imdb = m.groupValues[1]
            if (imdb.isNotEmpty()) return Title(imdb)
            return Title(null, if (m.groupValues[2] == "movie") "movie" else "tv", m.groupValues[3].toInt())
        }

        /** The best of TMDB's posters that say they are Hebrew: the best liked, then the largest. */
        fun hebrewPoster(images: JSONObject): String? {
            val posters = images.optJSONArray("posters") ?: return null
            return (0 until posters.length()).mapNotNull { posters.optJSONObject(it) }
                .filter { (it.opt("iso_639_1") as? String) == "he" && it.optInt("width") >= 300 && it.optDouble("aspect_ratio", 0.667) in 0.6..0.75 }
                .filter { it.optString("file_path").startsWith("/") }
                .maxWithOrNull(compareBy({ it.optDouble("vote_average", 0.0) }, { it.optInt("width") }))
                ?.optString("file_path")
        }
    }
}
