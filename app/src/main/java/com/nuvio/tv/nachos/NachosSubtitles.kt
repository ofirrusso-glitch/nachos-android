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
 * the providers, checks which subtitles belong to the video file, and can translate one that does
 * into Hebrew with AI when no fitting Hebrew one exists. The player then times the chosen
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

    /**
     * What is known about the video file itself, so the backend can tell which subtitles belong to it.
     * [referenceStarts]: when each line of one of the video's own subtitle tracks begins (ms), the
     * strongest evidence there is. Times only; no text leaves the device with it.
     */
    data class Evidence(
        val durationMs: Long? = null,
        val audioLanguage: String? = null,
        /** Languages of the video's own full subtitle tracks (not the forced ones). */
        val embedded: List<String> = emptyList(),
        val referenceLanguage: String? = null,
        val referenceStarts: List<Long> = emptyList()
    )

    /** The Hebrew subtitle to show only when nothing that fits could be found or translated. */
    @Volatile var lastResortId: String? = null
        private set

    /** The backend says that a translation is no use here (null: one from before it said so). */
    @Volatile var translationWanted: Boolean? = null
        private set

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

    /** The subtitles of a title, the one to show first; [auto]: the app is choosing on its own. */
    suspend fun search(
        lookupIn: Lookup,
        languages: List<String>,
        evidence: Evidence? = null,
        auto: Boolean = true
    ): List<Subtitle> = withContext(Dispatchers.IO) {
        val known = knownTitles[lookupIn.imdbId]
        val lookup = if (known != null && lookupIn.title.isNullOrBlank()) lookupIn.copy(title = known.first, year = lookupIn.year ?: known.second) else lookupIn
        if (lookup.filename != null || currentLookup?.imdbId != lookup.imdbId) currentLookup = lookup
        lastResortId = null
        translationWanted = null
        val access = account.backendAccess(FUNCTION) ?: return@withContext emptyList()
        val body = buildJsonObject {
            put("action", "search")
            put("auto", auto)
            put("imdb", lookup.imdbId)
            put("type", if (lookup.isEpisode) "series" else "movie")
            lookup.season?.let { put("season", it) }
            lookup.episode?.let { put("episode", it) }
            lookup.filename?.takeIf { it.isNotBlank() }?.let { put("filename", it.take(300)) }
            lookup.title?.takeIf { it.isNotBlank() }?.let { put("title", it) }
            lookup.year?.let { put("year", it) }
            put("languages", buildJsonArray { languages.forEach { add(JsonPrimitive(it)) } })
            putEvidence(evidence)
        }
        val result = post(access, body) ?: return@withContext emptyList()
        val list = (result["results"] as? JsonArray).orEmpty()
        // A backend from before the check doesn't send "autoSelect": its list is used as it always was.
        val checks = "autoSelect" in result
        val first = result.string("autoSelect")
        lastResortId = result.string("fallback")?.let { ID_PREFIX + it }
        translationWanted = result.string("needsTranslation")?.toBooleanStrictOrNull()
        list.mapNotNull { element ->
            val o = element as? JsonObject ?: return@mapNotNull null
            val id = o.string("id") ?: return@mapNotNull null
            val lang = o.string("lang") ?: return@mapNotNull null
            Subtitle(
                id = ID_PREFIX + id,
                url = fileUrl(access, id, lookup, o.string("shiftMs"), o.string("rate")),
                lang = lang,
                addonName = SOURCE_NAME,
                addonLogo = null,
                headers = access.headers,
                label = o.string("release")?.takeIf { it.isNotBlank() }?.take(120),
                suitable = if (checks) id == first || o.string("suitable") == "true" else null
            )
        }.sortedByDescending { it.id == ID_PREFIX + first }
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.putEvidence(evidence: Evidence?) {
        if (evidence == null) return
        evidence.durationMs?.takeIf { it > 0 }?.let { put("durationMs", it) }
        evidence.audioLanguage?.takeIf { it.isNotBlank() }?.let { put("audioLanguage", it) }
        if (evidence.embedded.isNotEmpty()) put("embedded", buildJsonArray { evidence.embedded.forEach { add(JsonPrimitive(it)) } })
        if (evidence.referenceStarts.isNotEmpty()) put("reference", buildJsonObject {
            evidence.referenceLanguage?.let { put("lang", it) }
            put("starts", buildJsonArray { evidence.referenceStarts.take(MAX_REFERENCE_LINES).forEach { add(JsonPrimitive(it)) } })
        })
    }

    /**
     * Makes a Hebrew subtitle with AI for the title being played, or returns null ([lastError] says
     * why). The backend looks for the source itself (Arabic, then English, then others) and only takes
     * one that belongs to this file. [own]: the text and language of a subtitle that came with the
     * video itself. The result is shared and cached, so a film is translated once for everyone.
     * [onProgress] is called only while a translation is really being made.
     */
    suspend fun translateToHebrew(
        title: String?,
        evidence: Evidence?,
        own: Pair<String, String>? = null,
        onProgress: (done: Int, total: Int, waiting: Boolean) -> Unit = { _, _, _ -> }
    ): Subtitle? = withContext(Dispatchers.IO) {
        lastError = null
        val lookup = currentLookup ?: return@withContext null
        var failures = 0
        // A long film takes many calls: it goes on as long as the count goes up.
        var best = -1
        var still = 0
        // The first question only asks how much there is to translate, so the screen can say so at once.
        var asking = true
        while (still < MAX_CALLS_WITHOUT_PROGRESS) {
            val access = account.backendAccess(FUNCTION) ?: return@withContext null
            val body = buildJsonObject {
                put("action", "translate")
                if (asking) put("begin", true)
                own?.let { (text, language) ->
                    put("sourceText", text)
                    put("sourceLang", language)
                }
                put("imdb", lookup.imdbId)
                lookup.season?.let { put("season", it) }
                lookup.episode?.let { put("episode", it) }
                lookup.filename?.takeIf { it.isNotBlank() }?.let { put("filename", it.substringAfterLast('/').take(300)) }
                lookup.year?.let { put("year", it) }
                putEvidence(evidence)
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
                continue
            }
            failures = 0
            val first = asking
            asking = false
            val status = result.string("status")
            val file = result.string("file")
            val done = (result["done"] as? JsonPrimitive)?.intOrNull ?: 0
            val total = (result["total"] as? JsonPrimitive)?.intOrNull ?: 0
            if (status != "done") onProgress(done, total, status == "waiting")
            if (first) { best = done; if (status == "working") continue }
            else if (done > best) { best = done; still = 0 } else still++
            // Another TV is translating the same subtitle right now: wait for it instead of
            // translating the same lines twice (the server answers "waiting").
            if (status == "waiting") {
                delay(WORKING_WAIT_MS)
                continue
            }
            if (status == "done" && file != null) {
                return@withContext Subtitle(
                    id = ID_PREFIX + file,
                    url = "${access.url}?file=${enc(file)}${moved(result.string("shiftMs"), result.string("rate"))}",
                    lang = "he",
                    addonName = SOURCE_NAME,
                    addonLogo = null,
                    headers = access.headers,
                    // The server may hand back a Hebrew subtitle that already existed instead.
                    label = if (result.string("existing") == "true") result.string("release")?.take(120) else TRANSLATED_LABEL,
                    suitable = true
                )
            }
            // No new part this time (a passing problem on the AI's side): not asked again at once.
            if (still > 0) delay(WORKING_WAIT_MS)
        }
        lastError = "translation_slow"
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

    /**
     * This subtitle was found good for this video file: everyone who plays the same file (or the same
     * release) gets it first from now on. No name or device is kept with it.
     */
    suspend fun savePick(subtitle: Subtitle, filename: String?, lookup: Lookup? = currentLookup) = withContext(Dispatchers.IO) {
        val id = subtitle.id.removePrefix(ID_PREFIX).takeIf { subtitle.id.startsWith(ID_PREFIX) } ?: return@withContext
        val name = filename?.takeIf { it.isNotBlank() } ?: return@withContext
        if (lookup == null) return@withContext
        val access = account.backendAccess(FUNCTION) ?: return@withContext
        post(access, buildJsonObject {
            put("action", "pick_save")
            put("imdb", lookup.imdbId)
            lookup.season?.let { put("season", it) }
            lookup.episode?.let { put("episode", it) }
            put("filename", name.take(300))
            put("lang", subtitle.lang)
            put("file", id)
        })
        Unit
    }

    /** What this device really watched with, for the owner's numbers (counted without names). */
    data class Used(val kind: String, val lang: String, val id: String = "", val provider: String = "", val release: String = "")

    /** Sent once for each video, after two minutes of watching. */
    suspend fun reportUse(used: Used, filename: String?, lookup: Lookup) = withContext(Dispatchers.IO) {
        val access = account.backendAccess(FUNCTION) ?: return@withContext
        val error = lastError // (this small report says nothing about the search or the translation)
        post(access, buildJsonObject {
            put("action", "used")
            put("imdb", lookup.imdbId)
            lookup.season?.let { put("season", it) }
            lookup.episode?.let { put("episode", it) }
            filename?.takeIf { it.isNotBlank() }?.let { put("filename", it.substringAfterLast('/').take(300)) }
            put("deviceId", account.deviceId)
            put("kind", used.kind)
            put("lang", used.lang)
            put("id", used.id)
            put("provider", used.provider)
            put("release", used.release)
        })
        lastError = error
        Unit
    }

    /** How far the backend found the file has to be moved to fit this video (it sends it corrected). */
    private fun moved(shiftMs: String?, rate: String?): String =
        shiftMs?.toDoubleOrNull()?.takeIf { it != 0.0 }?.let { "&shift=${it.toLong()}" }.orEmpty() +
            rate?.toDoubleOrNull()?.takeIf { it != 1.0 && it > 0 }?.let { "&rate=$it" }.orEmpty()

    private fun fileUrl(access: NachosBackendAccess, id: String, lookup: Lookup, shiftMs: String?, rate: String?): String {
        val episodePart = if (lookup.isEpisode) "&season=${lookup.season}&episode=${lookup.episode}" else ""
        return "${access.url}?file=${enc(id)}$episodePart${moved(shiftMs, rate)}"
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
        "translation_not_configured", "translation_key_invalid", "translation_model_unavailable",
        // The day's free AI allowance is used up, or the AI left too much untranslated: not today.
        "translation_quota", "translation_incomplete", "source_unusable", "source_unavailable", "source_too_big",
        "bad_file", "not_allowed", "unknown_action", "http_401", "http_403", "http_404"
    )

    private fun errorCode(text: String): String =
        runCatching { json.parseToJsonElement(text).jsonObject.string("error") }.getOrNull().orEmpty()

    companion object {
        private const val TAG = "NachosSubtitles"
        private const val FUNCTION = "subtitles"
        const val ID_PREFIX = "nachos:"
        const val TRANSLATED_LABEL = "AI"
        /** Where a subtitle came from is never shown; every built-in one is simply Nachos'. */
        const val SOURCE_NAME = "Nachos"
        private const val MAX_REFERENCE_LINES = 3000
        private const val MAX_CALLS_WITHOUT_PROGRESS = 20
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
