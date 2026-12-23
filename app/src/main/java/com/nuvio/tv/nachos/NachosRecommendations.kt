package com.nuvio.tv.nachos

import android.content.Context
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.data.remote.api.TmdbApi
import com.nuvio.tv.data.remote.api.TmdbDiscoverResult
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Nachos personal recommendations, one taste profile per Nachos profile.
 *
 * What a profile loved, liked, watched to the end or marked "not for me" is kept on the owner's
 * backend (so it follows the profile to every TV) and in a copy on this TV. "Picked for you" is
 * worked out here: TMDB's own "if you liked this" lists for the profile's latest favourites, added
 * up (newer and stronger marks count more), minus what its "not for me" titles lead to, without
 * anything already marked. Nothing is sent to an AI service.
 */
@Singleton
class NachosRecommendations @Inject constructor(
    @ApplicationContext private val context: Context,
    private val tmdbApi: TmdbApi,
    private val tmdbService: TmdbService,
    private val account: NachosAccountManager,
    private val profileManager: ProfileManager
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prefs = context.getSharedPreferences("nachos_taste", Context.MODE_PRIVATE)
    @Volatile private var pulledAt = HashMap<Int, Long>()
    @Volatile private var cache: Pair<String, List<MetaPreview>>? = null

    init {
        // Watched to the end counts as a like.
        NachosTasteHook.completed = { type, id, profileId -> scope.launch { mark(type, id, SIGNAL_LIKE, profileId, onlyIfNew = true) } }
    }

    private val mutableChanges = kotlinx.coroutines.flow.MutableStateFlow(0)

    /** Goes up when a mark was made, taken off or arrived from another device, on any profile. */
    val changes: kotlinx.coroutines.flow.StateFlow<Int> = mutableChanges

    /** What a profile has marked, newest first, and whether that was the person or came from watching. */
    fun marks(profileId: Int): List<NachosMark> {
        val data = local(profileId)
        return data.keys().asSequence().mapNotNull { k ->
            data.optJSONObject(k)?.let { NachosMark(k, it.optInt("s"), it.optLong("t"), it.optBoolean("a")) }
        }.filter { it.signal != 0 }.sortedByDescending { it.at }.toList()
    }

    /** Hears what the other devices marked, before "My Nachos" is looked at. */
    suspend fun refresh(profileId: Int) = withContext(Dispatchers.IO) { pull(profileId) }

    private fun profileId(): Int = profileManager.activeProfileId.value

    private fun local(profileId: Int): JSONObject =
        runCatching { JSONObject(prefs.getString("p$profileId", null) ?: "{}") }.getOrDefault(JSONObject())

    private fun saveLocal(profileId: Int, data: JSONObject) {
        prefs.edit().putString("p$profileId", data.toString()).apply()
        cache = null
        mutableChanges.value += 1
    }

    /** "movie:tmdb:603" for a title, or null when its TMDB id can't be found. */
    suspend fun itemKey(type: String, id: String, imdbId: String? = null): String? {
        val kind = if (type.equals("series", true) || type.equals("tv", true)) "series" else if (type.equals("movie", true)) "movie" else return null
        val tmdb = runCatching { tmdbService.ensureTmdbId(id, kind, fallbackImdbId = imdbId) }.getOrNull()?.toIntOrNull() ?: return null
        return "$kind:tmdb:$tmdb"
    }

    /** 0 is a mark that was taken off; it is kept so the other devices hear about it. */
    fun signal(key: String): Int? = local(profileId()).optJSONObject(key)?.optInt("s")?.takeIf { it != 0 }

    /** Saves a mark ([signal] null removes it) on this TV and on the backend. */
    suspend fun mark(type: String, id: String, signal: Int?, profileId: Int = profileId(), onlyIfNew: Boolean = false, imdbId: String? = null) {
        val key = itemKey(type, id, imdbId) ?: return
        setKey(key, signal, profileId, onlyIfNew)
    }

    suspend fun setKey(key: String, signal: Int?, profileId: Int = profileId(), onlyIfNew: Boolean = false) {
        val data = local(profileId)
        if (onlyIfNew && data.has(key)) return
        data.put(key, NachosTasteRules.mark(signal, System.currentTimeMillis(), auto = onlyIfNew))
        saveLocal(profileId, data)
        // Not reachable now: it stays marked as unsent and goes with the next round.
        scope.launch { sync(profileId) }
    }

    /** Fetches what other devices marked, at most every few minutes (a mark made here goes at once). */
    private suspend fun pull(profileId: Int) {
        val last = pulledAt[profileId] ?: 0L
        if (last > 0 && android.os.SystemClock.elapsedRealtime() - last < PULL_EVERY_MS) return
        sync(profileId)
    }

    private val syncMutex = kotlinx.coroutines.sync.Mutex()

    /** Sends the marks made here and takes over what is newer from the other devices. */
    private suspend fun sync(profileId: Int) = syncMutex.withLock {
        try {
            val user = account.signedInUserId() ?: return@withLock
            // Another account's place in the list means nothing here.
            var cursor = if (prefs.getString("user$profileId", null) == user) prefs.getLong("cursor$profileId", 0L) else 0L
            var more = true
            while (more) {
                val sending = NachosTasteRules.unsent(local(profileId), first = cursor == 0L)
                val answer = account.tasteSync(profileId, cursor, sending.toString()) ?: return@withLock
                val result = JSONObject(answer)
                // Read again: something may have been marked while this was on its way.
                saveLocal(profileId, NachosTasteRules.join(local(profileId), sending, result.optJSONArray("items") ?: org.json.JSONArray()))
                cursor = result.optLong("cursor", cursor)
                prefs.edit().putString("user$profileId", user).putLong("cursor$profileId", cursor).apply()
                more = result.optBoolean("more") || sending.length() == NachosTasteRules.AT_ONCE
            }
            pulledAt = HashMap(pulledAt).apply { put(profileId, android.os.SystemClock.elapsedRealtime()) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Marks not synced: ${e.javaClass.simpleName}")
        }
    }

    /** "Picked for you" for the active profile (empty until it has liked or watched something). */
    suspend fun forYou(kids: Boolean, language: String): List<MetaPreview> = withContext(Dispatchers.IO) {
        val profile = profileId()
        pull(profile)
        val data = local(profile)
        val cacheKey = "$profile|$kids|$language|${data.toString().hashCode()}"
        cache?.takeIf { it.first == cacheKey }?.let { return@withContext it.second }
        data class Mark(val key: String, val signal: Int, val at: Long)
        val marks = data.keys().asSequence().mapNotNull { k ->
            data.optJSONObject(k)?.let { Mark(k, it.optInt("s"), it.optLong("t")) }
        }.filter { it.signal != 0 }.toList()
        val liked = marks.filter { it.signal > 0 }.sortedByDescending { it.at }
        // The latest title has its own "Because you watched" row (when there are two or more), so
        // "For you" is built from the others and the two rows don't repeat each other.
        val seeds = (if (liked.size >= 2) liked.drop(1) else liked).take(MAX_SEEDS)
        if (seeds.isEmpty()) return@withContext emptyList()
        val against = marks.filter { it.signal < 0 }.sortedByDescending { it.at }.take(MAX_SEEDS / 2)
        val known = marks.mapTo(HashSet()) { it.key }
        val score = HashMap<String, Double>()
        val found = HashMap<String, Pair<String, TmdbDiscoverResult>>()
        coroutineScope {
            (seeds.mapIndexed { i, m -> Triple(m, 1.0 + (MAX_SEEDS - i) * 0.05, true) } +
                against.map { Triple(it, 0.7, false) }).map { (mark, recency, positive) ->
                async {
                    val parts = mark.key.split(':')
                    val kind = parts[0]
                    val path = (if (kind == "series") "tv" else "movie") + "/" + parts[2] + "/recommendations"
                    val results = runCatching {
                        tmdbApi.nachosList(path, mapOf("api_key" to NachosKeys.tmdb, "language" to language, "page" to "1")).body()?.results
                    }.getOrNull().orEmpty()
                    Triple(mark, recency * (if (positive) mark.signal.toDouble() else -1.0), results.map { kind to it })
                }
            }.awaitAll()
        }.forEach { (_, weight, results) ->
            results.forEachIndexed { rank, (kind, r) ->
                val key = "$kind:tmdb:${r.id}"
                if (key in known) return@forEachIndexed
                if (kids && r.genreIds.orEmpty().none { it in KIDS_GENRES }) return@forEachIndexed
                score[key] = (score[key] ?: 0.0) + weight / (1.0 + rank * 0.15)
                if (weight > 0) found.putIfAbsent(key, kind to r)
            }
        }
        val list = score.entries.filter { it.value > 0 && it.key in found }
            .sortedByDescending { it.value }
            .take(MAX_RESULTS)
            .mapNotNull { (key, _) -> found[key]?.let { (kind, r) -> r.toPreview(kind) } }
        cache = cacheKey to list
        list
    }

    /** The title this profile liked or finished most recently, and TMDB's picks like it. */
    suspend fun becauseYouWatched(language: String): Pair<String, List<MetaPreview>>? = withContext(Dispatchers.IO) {
        val profile = profileId()
        pull(profile)
        val data = local(profile)
        val marks = data.keys().asSequence().mapNotNull { k -> data.optJSONObject(k)?.let { Triple(k, it.optInt("s"), it.optLong("t")) } }.filter { it.second != 0 }.toList()
        val liked = marks.filter { it.second > 0 }
        // With one title only, "For you" already shows its picks.
        if (liked.size < 2) return@withContext null
        val latest = liked.maxByOrNull { it.third } ?: return@withContext null
        val parts = latest.first.split(':')
        val kind = parts[0]
        val base = (if (kind == "series") "tv" else "movie") + "/" + parts.getOrElse(2) { return@withContext null }
        val name = runCatching {
            val c = java.net.URL("https://api.themoviedb.org/3/$base?api_key=${java.net.URLEncoder.encode(NachosKeys.tmdb, "UTF-8")}&language=$language")
                .openConnection() as java.net.HttpURLConnection
            try {
                c.connectTimeout = 6_000; c.readTimeout = 8_000
                if (c.responseCode != 200) null
                else org.json.JSONObject(c.inputStream.bufferedReader().use { it.readText() }).let { j ->
                    (j.optString("title").ifBlank { j.optString("name") }).takeIf { it.isNotBlank() }
                }
            } finally { c.disconnect() }
        }.getOrNull() ?: return@withContext null
        val known = marks.mapTo(HashSet()) { it.first }
        val items = runCatching {
            tmdbApi.nachosList("$base/recommendations", mapOf("api_key" to NachosKeys.tmdb, "language" to language, "page" to "1")).body()?.results
        }.getOrNull().orEmpty()
            .filter { "$kind:tmdb:${it.id}" !in known }
            .mapNotNull { it.toPreview(kind) }
        if (items.isEmpty()) null else name to items
    }

    private fun TmdbDiscoverResult.toPreview(kind: String): MetaPreview? {
        val title = (title ?: name ?: originalTitle ?: originalName)?.takeIf { it.isNotBlank() } ?: return null
        val series = kind == "series"
        return MetaPreview(
            id = "tmdb:$id",
            type = if (series) ContentType.SERIES else ContentType.MOVIE,
            rawType = if (series) "series" else "movie",
            name = title,
            poster = posterPath?.let { "https://image.tmdb.org/t/p/w500$it" },
            posterShape = PosterShape.POSTER,
            background = backdropPath?.let { "https://image.tmdb.org/t/p/w1280$it" },
            logo = null,
            description = overview?.takeIf { it.isNotBlank() },
            releaseInfo = (if (series) firstAirDate else releaseDate)?.take(4),
            released = (if (series) firstAirDate else releaseDate)?.takeIf { it.isNotBlank() },
            imdbRating = voteAverage?.toFloat(),
            voteCount = voteCount,
            genres = NachosGenres.names(genreIds, nachosAppLanguage() == "he")
        )
    }

    companion object {
        private const val TAG = "NachosTaste"
        const val SIGNAL_LOVE = 2
        const val SIGNAL_LIKE = 1
        const val SIGNAL_NOT_FOR_ME = -1
        private const val MAX_SEEDS = 12
        private const val MAX_RESULTS = 60
        private const val PULL_EVERY_MS = 3 * 60 * 1000L
        /** Animation, Family, Kids. */
        val KIDS_GENRES = setOf(16, 10751, 10762)
    }
}

/** Set by [NachosRecommendations]; called when a title is watched to the end. */
object NachosTasteHook {
    @Volatile var completed: ((type: String, id: String, profileId: Int) -> Unit)? = null
}

/** The details page's "I like this" / "Not for me" buttons. */
class NachosTasteState(val signal: Int?, val toggle: (Int) -> Unit)

@Composable
fun rememberNachosTaste(meta: Meta): NachosTasteState? {
    val context = LocalContext.current
    val recs = remember {
        runCatching {
            dagger.hilt.android.EntryPointAccessors.fromApplication(context.applicationContext, NachosKidsEntryPoint::class.java)
                .nachosRecommendations()
        }.getOrNull()
    } ?: return null
    val scope = rememberCoroutineScope()
    var key by remember(meta.id) { mutableStateOf<String?>(null) }
    var signal by remember(meta.id) { mutableStateOf<Int?>(null) }
    androidx.compose.runtime.LaunchedEffect(meta.id) {
        key = recs.itemKey(meta.apiType, meta.id, meta.imdbId)
        signal = key?.let { recs.signal(it) }
    }
    val k = key ?: return null
    return NachosTasteState(signal) { wanted ->
        val next = if (signal == wanted) null else wanted
        signal = next
        scope.launch { recs.setKey(k, next) }
    }
}
