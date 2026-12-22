package com.nuvio.tv.nachos

import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** Titles picked by hand in the dashboard ((is a show, TMDB id), in order), read from TMDB. */
internal suspend fun nachosPickedTitles(picked: List<Pair<Boolean, Int>>, language: String): List<MetaPreview> = withContext(Dispatchers.IO) {
    val gate = kotlinx.coroutines.sync.Semaphore(6)
    kotlinx.coroutines.coroutineScope {
        picked.map { (series, id) ->
            async {
                gate.withPermit {
                    runCatching {
                        val kind = if (series) "tv" else "movie"
                        val url = java.net.URL("https://api.themoviedb.org/3/$kind/$id?api_key=${java.net.URLEncoder.encode(NachosKeys.tmdb, "UTF-8")}&language=$language")
                        val c = url.openConnection() as java.net.HttpURLConnection
                        try {
                            c.connectTimeout = 6_000
                            c.readTimeout = 8_000
                            if (c.responseCode != 200) return@runCatching null
                            val j = org.json.JSONObject(c.inputStream.bufferedReader().use { it.readText() })
                            val title = j.optString(if (series) "name" else "title").ifBlank { return@runCatching null }
                            val date = j.optString(if (series) "first_air_date" else "release_date")
                            MetaPreview(
                                id = "tmdb:$id",
                                type = if (series) ContentType.SERIES else ContentType.MOVIE,
                                rawType = if (series) "series" else "movie",
                                name = title,
                                poster = j.optString("poster_path").takeIf { it.isNotBlank() }?.let { "https://image.tmdb.org/t/p/w500$it" },
                                posterShape = PosterShape.POSTER,
                                background = j.optString("backdrop_path").takeIf { it.isNotBlank() }?.let { "https://image.tmdb.org/t/p/w1280$it" },
                                logo = null,
                                description = j.optString("overview").takeIf { it.isNotBlank() },
                                releaseInfo = date.take(4).ifBlank { null },
                                released = date.ifBlank { null },
                                imdbRating = j.optDouble("vote_average").takeIf { !it.isNaN() }?.toFloat(),
                                voteCount = j.optInt("vote_count"),
                                genres = NachosGenres.names(j.optJSONArray("genres")?.let { g -> (0 until g.length()).map { g.getJSONObject(it).optInt("id") } }, language == "he")
                            )
                        } finally {
                            c.disconnect()
                        }
                    }.getOrNull()
                }
            }
        }.awaitAll()
    }.filterNotNull()
}
