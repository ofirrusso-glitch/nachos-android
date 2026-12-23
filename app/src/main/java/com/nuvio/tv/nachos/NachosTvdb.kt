package com.nuvio.tv.nachos

import com.nuvio.tv.domain.model.Meta
import dagger.Lazy
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * TheTVDB for Israeli titles, through the Nachos server: it has the key, the apps never do. It is asked
 * only about what TMDB lacks in Hebrew. Its terms ask to be named where its texts are shown, so the
 * title page says so ([used]).
 */
@Singleton
class NachosTvdb @Inject constructor(private val account: Lazy<NachosAccountManager>) {
    private val kept = ConcurrentHashMap<String, Extra>()
    private val credited = ConcurrentHashMap.newKeySet<String>()

    data class Episode(val name: String?, val overview: String?, val still: String?)
    data class Extra(val name: String?, val overview: String?, val episodes: Map<Pair<Int, Int>, Episode>)

    /** Was anything on this title's page taken from TheTVDB? */
    fun used(metaId: String): Boolean = metaId in credited

    /** Waits briefly; an answer that isn't in yet is kept by the server and shows the next time. */
    suspend fun fill(meta: Meta, tmdb: String, series: Boolean, language: String): Meta {
        if (!com.nuvio.tv.NachosFeatures.TVDB) return meta
        val lang = if (language.startsWith("en", ignoreCase = true)) "en" else "he"
        val title = "${if (series) "series" else "movie"}:tmdb:$tmdb"
        val extra = kept["$lang:$title"] ?: try {
            withTimeoutOrNull(WAIT_MS) { account.get().tvdbTitle(title, lang) }?.let(::parse)?.also {
                if (kept.size > 200) kept.clear()
                // An empty answer may only mean that TheTVDB didn't answer this time.
                if (it.name != null || it.overview != null || it.episodes.isNotEmpty()) kept["$lang:$title"] = it
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } ?: return meta
        val filled = merge(meta, extra, lang == "he")
        if (filled != meta) credited.add(meta.id)
        return filled
    }

    /** Israeli titles that TheTVDB knows by this Hebrew name; empty when there is no answer. */
    suspend fun search(query: String): List<NachosSearchRules.Hit> = try {
        if (!com.nuvio.tv.NachosFeatures.TVDB || !hebrew(query)) emptyList() else account.get().tvdbSearch(query)?.let(::hits).orEmpty()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        emptyList()
    }

    companion object {
        private const val WAIT_MS = 3_500L
        private val GENERIC = Regex("(?i)\\s*(episode|פרק)\\s*\\d+\\s*")
        fun hebrew(text: String?): Boolean = text?.any { it in '\u0590'..'\u05FF' } == true

        private fun JSONObject.text(name: String): String? = optString(name).trim().takeIf { it.isNotEmpty() && !isNull(name) }

        fun parse(json: String): Extra? = runCatching {
            val answer = JSONObject(json)
            val list = answer.optJSONArray("episodes") ?: return null
            Extra(answer.text("name"), answer.text("overview"), (0 until list.length()).associate { i ->
                val e = list.getJSONObject(i)
                (e.getInt("season") to e.getInt("episode")) to Episode(e.text("name"), e.text("overview"), e.text("still")?.takeIf { it.startsWith("https://") })
            })
        }.getOrNull()

        fun hits(json: String): List<NachosSearchRules.Hit> = runCatching {
            val list = JSONObject(json).optJSONArray("hits") ?: return emptyList()
            (0 until list.length()).mapNotNull { i ->
                val h = list.getJSONObject(i)
                val names = h.optJSONArray("names")?.let { n -> (0 until n.length()).map(n::getString) }.orEmpty()
                val tmdb = h.optLong("tmdb").takeIf { it > 0 } ?: return@mapNotNull null
                NachosSearchRules.Hit(tmdb, h.optString("type") == "series", names, h.optInt("year").takeIf { it > 0 }, h.text("imdb"))
            }
        }.getOrDefault(emptyList())

        /** TheTVDB's names join TMDB's for the same title; titles only it found are added at the end. */
        fun join(tmdb: List<NachosSearchRules.Hit>, extra: List<NachosSearchRules.Hit>): List<NachosSearchRules.Hit> {
            if (extra.isEmpty()) return tmdb
            val more = extra.associateBy { it.series to it.tmdb }
            val known = tmdb.mapTo(HashSet()) { it.series to it.tmdb }
            return tmdb.map { hit ->
                val other = more[hit.series to hit.tmdb] ?: return@map hit
                hit.copy(names = (hit.names + other.names).distinct(), imdb = hit.imdb ?: other.imdb, year = hit.year ?: other.year)
            } + extra.filterNot { (it.series to it.tmdb) in known }
        }

        /** Only what the page lacks: a text already in the wanted language stays. */
        fun merge(meta: Meta, extra: Extra, hebrewPage: Boolean): Meta {
            fun lacks(text: String?) = text.isNullOrBlank() || (hebrewPage && !hebrew(text))
            return meta.copy(
                name = extra.name?.takeIf { lacks(meta.name) } ?: meta.name,
                description = extra.overview?.takeIf { lacks(meta.description) } ?: meta.description,
                videos = meta.videos.map { video ->
                    val e = video.season?.let { s -> video.episode?.let { n -> extra.episodes[s to n] } } ?: return@map video
                    video.copy(
                        title = e.name?.takeIf { lacks(video.title) || GENERIC.matches(video.title) } ?: video.title,
                        overview = e.overview?.takeIf { lacks(video.overview) } ?: video.overview,
                        thumbnail = video.thumbnail?.takeIf { it.isNotBlank() } ?: e.still
                    )
                }
            )
        }
    }
}

@EntryPoint
@InstallIn(SingletonComponent::class)
interface NachosTvdbEntryPoint {
    fun nachosTvdb(): NachosTvdb
}
