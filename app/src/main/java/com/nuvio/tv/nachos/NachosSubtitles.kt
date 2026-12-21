package com.nuvio.tv.nachos

import android.util.Log
import com.nuvio.tv.domain.model.Subtitle
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Built-in subtitles for everyone (no add-ons, no keys on the device): the backend searches
 * OpenSubtitles, SubDL, Wizdom and Ktuvit, ranks them against the video file, and can translate
 * a subtitle into Hebrew with AI when no Hebrew one exists. The player then times the chosen
 * subtitle to the video with its automatic sync (embedded subtitles, then the audio).
 */
@Singleton
class NachosSubtitles @Inject constructor(
    private val account: NachosAccountManager
) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(130, TimeUnit.SECONDS)
        .callTimeout(140, TimeUnit.SECONDS)
        .build()
    private val json = Json { ignoreUnknownKeys = true }

    /** What to look for: an IMDb title, and for an episode its season and number. */
    data class Lookup(
        val imdbId: String,
        val season: Int?,
        val episode: Int?,
        val filename: String?,
        val title: String? = null,
        val year: Int? = null
    ) {
        val isEpisode: Boolean get() = season != null && episode != null

        companion object {
            /** From the ids the player uses: "tt0133093", or "tt0903747" + "tt0903747:1:2" for an episode. */
            fun from(id: String, videoId: String?, filename: String?): Lookup? {
                val imdb = Regex("^tt\\d{5,10}").find(id)?.value
                    ?: videoId?.let { Regex("^tt\\d{5,10}").find(it)?.value }
                    ?: return null
                val parts = videoId?.split(':').orEmpty()
                val season = parts.getOrNull(1)?.toIntOrNull()
                val episode = parts.getOrNull(2)?.toIntOrNull()
                return Lookup(imdb, season, episode, filename)
            }
        }
    }

    /** Ranked subtitles (best match first) in the person's languages, ready for the player. */
    /** The title being played (from its subtitle search), so a translation can find another source. */
    @Volatile var currentLookup: Lookup? = null
        private set

    /** Titles and years seen on title pages, so a search from the player can send them too (P1). */
    private val knownTitles = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Int?>>()

    fun rememberTitle(imdbId: String, title: String?, year: Int?) {
        if (title.isNullOrBlank() || !Regex("^tt\\d{5,10}$").matches(imdbId)) return
        if (knownTitles.size > 200) knownTitles.clear()
        knownTitles[imdbId] = title to year
    }

    suspend fun search(lookupIn: Lookup, languages: List<String>): List<Subtitle> = withContext(Dispatchers.IO) {
        val known = knownTitles[lookupIn.imdbId]
        val lookup = if (known != null && lookupIn.title.isNullOrBlank()) lookupIn.copy(title = known.first, year = lookupIn.year ?: known.second) else lookupIn
        if (lookup.filename != null || currentLookup?.imdbId != lookup.imdbId) currentLookup = lookup
        val access = account.backendAccess(FUNCTION) ?: return@withContext emptyList()
        val body = buildJsonObject {
            put("action", "search")
            put("imdb", lookup.imdbId)
            put("type", if (lookup.isEpisode) "series" else "movie")
            lookup.season?.let { put("season", it) }
            lookup.episode?.let { put("episode", it) }
            lookup.filename?.takeIf { it.isNotBlank() }?.let { put("filename", it.take(300)) }
            lookup.title?.takeIf { it.isNotBlank() }?.let { put("title", it) }
            lookup.year?.let { put("year", it) }
            put("languages", buildJsonArray { languages.forEach { add(JsonPrimitive(it)) } })
        }
        val result = post(access, body) ?: return@withContext emptyList()
        val list = (result["results"] as? JsonArray).orEmpty()
        list.mapNotNull { element ->
            val o = element as? JsonObject ?: return@mapNotNull null
            val id = o.string("id") ?: return@mapNotNull null
            val lang = o.string("lang") ?: return@mapNotNull null
            val provider = o.string("provider").orEmpty()
            val release = o.string("release").orEmpty()
            Subtitle(
                id = ID_PREFIX + id,
                url = fileUrl(access, id, lookup),
                lang = lang,
                addonName = if (provider.isBlank()) "Nachos" else "Nachos · $provider",
                addonLogo = null,
                headers = access.headers,
                label = release.takeIf { it.isNotBlank() }?.take(120)
            )
        }
    }

    /**
     * Translates one of the built-in subtitles into Hebrew (shared and cached on the backend, so
     * a film is translated once for everyone). Returns the Hebrew subtitle, or null if it failed.
     */
    suspend fun translateToHebrew(
        source: Subtitle,
        title: String?,
        /** The subtitle's text, for one that isn't from the built-in search (server or add-on). */
        sourceText: String? = null,
        /** The video's length, so a subtitle made for another cut isn't used. */
        durationMs: Long? = null,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }
    ): Subtitle? = withContext(Dispatchers.IO) {
        val sourceId = source.id.removePrefix(ID_PREFIX).takeIf { source.id.startsWith(ID_PREFIX) }
        // The title being played: when this subtitle can't be used, the server finds another one.
        val lookup = currentLookup
        if (sourceId == null && sourceText.isNullOrBlank() && lookup == null) return@withContext null
        // The episode (for a series) travels in the source's address.
        val season = Regex("[?&]season=(\\d+)").find(source.url)?.groupValues?.get(1)?.toIntOrNull()
        val episode = Regex("[?&]episode=(\\d+)").find(source.url)?.groupValues?.get(1)?.toIntOrNull()
        var failures = 0
        repeat(MAX_TRANSLATE_CALLS) { _ ->
            val access = account.backendAccess(FUNCTION) ?: return@withContext null
            val body = buildJsonObject {
                put("action", "translate")
                if (sourceId != null) put("source", sourceId) else if (!sourceText.isNullOrBlank()) put("sourceText", sourceText)
                (season ?: lookup?.season)?.let { put("season", it) }
                (episode ?: lookup?.episode)?.let { put("episode", it) }
                lookup?.let { l ->
                    put("imdb", l.imdbId)
                    l.filename?.takeIf { it.isNotBlank() }?.let { put("filename", it.substringAfterLast('/').take(300)) }
                    l.year?.let { put("year", it) }
                }
                durationMs?.takeIf { it > 0 }?.let { put("durationMs", it) }
                title?.takeIf { it.isNotBlank() }?.let { put("title", it.take(200)) }
            }
            val result = post(access, body)
            if (result == null) {
                // A problem asking again won't fix: stop now and say so (the bar no longer waits forever).
                if (finalError(lastError)) return@withContext null
                // Busy (the free AI tier's per-minute limit) or a passing error: wait a little, then go on.
                failures++
                if (failures >= MAX_TRANSLATE_FAILURES) return@withContext null
                delay(RETRY_WAIT_MS * failures)
                return@repeat
            }
            failures = 0
            val status = result.string("status")
            val file = result.string("file")
            val done = (result["done"] as? JsonPrimitive)?.intOrNull ?: 0
            val total = (result["total"] as? JsonPrimitive)?.intOrNull ?: 0
            onProgress(done, total)
            // Another TV is translating the same subtitle right now: wait for it instead of
            // translating the same lines twice (the server answers "waiting").
            if (status == "waiting") {
                delay(WORKING_WAIT_MS)
                return@repeat
            }
            if (status == "done" && file != null) {
                return@withContext Subtitle(
                    id = ID_PREFIX + file,
                    url = "${access.url}?file=${enc(file)}",
                    lang = "he",
                    addonName = "Nachos · AI",
                    addonLogo = null,
                    headers = access.headers,
                    label = TRANSLATED_LABEL
                )
            }
        }
        null
    }

    /**
     * Shares subtitles this TV found in Telegram with the subtitles system, so they are ranked with
     * the other providers here and offered to every TV from now on. [items]: (subtitle id
     * "tg:<chat>:<message>", release name, text). Returns the ids that were kept.
     */
    suspend fun shareTelegram(lookup: Lookup, items: List<Triple<String, String, String>>): Set<String> = withContext(Dispatchers.IO) {
        if (items.isEmpty()) return@withContext emptySet()
        val access = account.backendAccess(FUNCTION) ?: return@withContext emptySet()
        val result = post(access, buildJsonObject {
            put("action", "contribute")
            put("imdb", lookup.imdbId)
            if (lookup.isEpisode) {
                put("season", lookup.season)
                put("episode", lookup.episode)
            }
            put("items", buildJsonArray {
                items.take(6).forEach { (id, release, text) ->
                    add(buildJsonObject {
                        put("id", id)
                        put("release", release.take(300))
                        put("text", text)
                    })
                }
            })
        }) ?: return@withContext emptySet()
        (result["saved"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.toSet()
    }

    /**
     * "Out of sync" for this video file: remembered for everyone, so this subtitle is never picked
     * first again for the same file.
     */
    suspend fun reportOutOfSync(subtitle: Subtitle, filename: String?) = withContext(Dispatchers.IO) {
        val id = subtitle.id.removePrefix(ID_PREFIX).takeIf { subtitle.id.startsWith(ID_PREFIX) } ?: return@withContext
        val name = filename?.takeIf { it.isNotBlank() } ?: return@withContext
        val access = account.backendAccess(FUNCTION) ?: return@withContext
        post(access, buildJsonObject {
            put("action", "report_unsynced")
            put("file", id)
            put("filename", name.take(300))
        })
        Unit
    }

    private fun fileUrl(access: NachosBackendAccess, id: String, lookup: Lookup): String {
        val episodePart = if (lookup.isEpisode) "&season=${lookup.season}&episode=${lookup.episode}" else ""
        return "${access.url}?file=${enc(id)}$episodePart"
    }

    private fun post(access: NachosBackendAccess, body: JsonObject): JsonObject? {
        val request = Request.Builder()
            .url(access.url)
            .apply { access.headers.forEach { (k, v) -> header(k, v) } }
            .header("Accept", "application/json")
            .post(json.encodeToString(JsonElement.serializer(), body).toRequestBody(JSON_TYPE))
            .build()
        return try {
            http.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    lastError = errorCode(text).ifEmpty { "http_${response.code}" }
                    Log.w(TAG, "subtitles ${body.string("action")}: HTTP ${response.code} $lastError")
                    return null
                }
                lastError = null
                json.parseToJsonElement(text).jsonObject
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: IOException) {
            lastError = "network"
            Log.w(TAG, "subtitles ${body.string("action")}: ${error.javaClass.simpleName}")
            null
        } catch (error: RuntimeException) {
            Log.w(TAG, "subtitles ${body.string("action")}: bad answer")
            null
        }
    }

    /** The backend's error code from the last call (null when it worked). */
    @Volatile var lastError: String? = null
        private set

    /** Errors that won't go away by asking again (no AI key on the server, a subtitle that can't be read…). */
    private fun finalError(code: String?): Boolean = code in setOf(
        "translation_not_configured", "translation_key_invalid", "translation_model_unavailable", "source_unusable", "source_too_big",
        "bad_file", "not_allowed", "unknown_action", "http_401", "http_403", "http_404"
    )

    private fun errorCode(text: String): String =
        runCatching { json.parseToJsonElement(text).jsonObject.string("error") }.getOrNull().orEmpty()

    companion object {
        private const val TAG = "NachosSubtitles"
        private const val FUNCTION = "subtitles"
        const val ID_PREFIX = "nachos:"
        const val TRANSLATED_LABEL = "AI"
        private const val MAX_TRANSLATE_CALLS = 40
        private const val RETRY_WAIT_MS = 8_000L
        private const val MAX_TRANSLATE_FAILURES = 5
        private val JSON_TYPE = "application/json".toMediaType()

        private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

        private const val WORKING_WAIT_MS = 8_000L
        fun isTranslation(subtitle: Subtitle): Boolean = subtitle.id.startsWith("${ID_PREFIX}ai:")
    }
}

private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

/** For code that Hilt doesn't construct (the player's controller). */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface NachosSubtitlesEntryPoint {
    fun nachosSubtitles(): NachosSubtitles
}
