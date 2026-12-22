package com.nuvio.tv.data.repository

import android.content.Context
import android.util.Log
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.network.safeApiCall
import com.nuvio.tv.data.local.AddonPreferences
import com.nuvio.tv.data.mediaserver.ServerItemRef
import com.nuvio.tv.data.remote.api.AddonApi
import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.Subtitle
import com.nuvio.tv.domain.model.enabledAddons
import com.nuvio.tv.domain.repository.SubtitleRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject

class SubtitleRepositoryImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val api: AddonApi,
    private val addonRepository: AddonRepositoryImpl,
    private val serverCatalog: dagger.Lazy<com.nuvio.tv.data.mediaserver.ServerCatalog>,
    private val nachosSubtitles: dagger.Lazy<com.nuvio.tv.nachos.NachosSubtitles>,
    private val nachosTelegram: dagger.Lazy<com.nuvio.tv.nachos.NachosTelegram>,
    private val tmdbService: com.nuvio.tv.core.tmdb.TmdbService
) : SubtitleRepository {

    companion object {
        private const val TAG = "SubtitleRepository"
        /** Nachos: Hebrew first; English as the fallback (and the source for an AI translation). */
        private val NACHOS_LANGUAGES = listOf("he", "en")
        private const val PER_ADDON_TIMEOUT_MS = 20_000L
    }

    override suspend fun getSubtitles(
        type: String,
        id: String,
        videoId: String?,
        videoHash: String?,
        videoSize: Long?,
        filename: String?,
        evidence: com.nuvio.tv.nachos.NachosSubtitles.Evidence?,
        auto: Boolean,
        onProgress: ((completed: Int, total: Int, addonName: String?) -> Unit)?,
        onSubtitlesEmitted: ((List<Subtitle>) -> Unit)?
    ): List<Subtitle> {
        var lookupId = id
        var lookupVideoId = videoId
        if (ServerItemRef.isServerId(id) || ServerItemRef.isServerId(videoId)) {
            // Nachos: a title from Jellyfin/Emby is looked up by its IMDb id (and season/episode),
            // so the built-in subtitles and the add-ons can find subtitles for it too.
            val mapped = runCatching { serverTitleOnImdb(id, videoId) }
                .onFailure { if (it is CancellationException) throw it }
                .getOrNull() ?: return emptyList()
            lookupId = mapped.first
            lookupVideoId = mapped.second
        }
        // Nachos: a title opened from a collection, the search or "Picked for you" goes by its TMDB
        // number. Subtitles (and the translations other devices made) are kept by IMDb id, so nothing
        // was found for those, on Android only.
        val wanted = com.nuvio.tv.nachos.NachosTitleId.of(lookupId, lookupVideoId)
        if (wanted != null && wanted.imdb == null && wanted.tmdb != null) {
            val kind = if (canonicalSubtitleType(type) == "movie") "movie" else "series"
            val imdb = runCatching { tmdbService.tmdbToImdb(wanted.tmdb, kind) }
                .onFailure { if (it is CancellationException) throw it }
                .getOrNull()?.takeIf { it.startsWith("tt") }
            if (imdb != null) {
                lookupId = imdb
                lookupVideoId = if (wanted.season != null && wanted.episode != null) "$imdb:${wanted.season}:${wanted.episode}" else imdb
            }
        }
        return withNachosSubtitles(type, lookupId, lookupVideoId, videoHash, videoSize, filename, evidence, auto, onProgress, onSubtitlesEmitted)
    }

    /**
     * Nachos: the built-in subtitles (through the backend, which checks which of them belong to
     * this very file) are searched next to any add-ons and listed before them.
     */
    private suspend fun withNachosSubtitles(
        type: String,
        id: String,
        videoId: String?,
        videoHash: String?,
        videoSize: Long?,
        filename: String?,
        evidence: com.nuvio.tv.nachos.NachosSubtitles.Evidence?,
        auto: Boolean,
        onProgress: ((completed: Int, total: Int, addonName: String?) -> Unit)?,
        onSubtitlesEmitted: ((List<Subtitle>) -> Unit)?
    ): List<Subtitle> = coroutineScope {
        val builtIn = java.util.concurrent.atomic.AtomicReference<List<Subtitle>>(emptyList())
        val fromAddons = java.util.concurrent.atomic.AtomicReference<List<Subtitle>>(emptyList())
        val fromTelegram = java.util.concurrent.atomic.AtomicReference<List<Subtitle>>(emptyList())
        val reRankedDone = java.util.concurrent.atomic.AtomicBoolean(false)
        val lookup = com.nuvio.tv.nachos.NachosSubtitles.Lookup.from(id, videoId, filename)
        val builtInJob = async {
            if (lookup == null) return@async emptyList<Subtitle>()
            val found = try {
                nachosSubtitles.get().search(lookup, NACHOS_LANGUAGES, evidence, auto)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Built-in subtitles failed: ${e.javaClass.simpleName}")
                emptyList()
            }
            if (!reRankedDone.get()) builtIn.set(found)
            if (found.isNotEmpty() && onSubtitlesEmitted != null) {
                withContext(Dispatchers.Main.immediate) { onSubtitlesEmitted.invoke(builtIn.get() + fromTelegram.get() + fromAddons.get()) }
            }
            found
        }
        // Nachos: subtitles from the person's own Telegram account (when signed in on this TV).
        val telegramJob = async {
            if (lookup == null) return@async emptyList<Subtitle>()
            // Already shared from Telegram (by this TV or another one): the system has them, ranked,
            // so Telegram isn't searched again. Nor when one that belongs to this file was already found.
            val before = builtInJob.await()
            if (before.any { it.id.startsWith("${com.nuvio.tv.nachos.NachosSubtitles.ID_PREFIX}tg:") }) return@async emptyList<Subtitle>()
            if (auto && before.any { it.lang == "he" && it.suitable == true }) return@async emptyList<Subtitle>()
            val found = try {
                kotlinx.coroutines.withTimeoutOrNull(25_000L) {
                    nachosTelegram.get().searchSubtitles(lookup.imdbId, lookup.season, lookup.episode, filename)
                }.orEmpty().map { it.copy(suitable = false) } // not checked against this file (yet)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Telegram subtitles failed: ${e.javaClass.simpleName}")
                emptyList()
            }
            if (found.isEmpty()) return@async emptyList<Subtitle>()
            // Shared with the subtitles system: ranked there with every other provider for this
            // file (and offered to every TV from now on). The list is then asked for again, so
            // the Telegram subtitles sit in their right place instead of being added at the end.
            val shared = try {
                val items = found.mapNotNull { sub ->
                    val parts = sub.id.removePrefix("telegram:").split(':')
                    if (!sub.id.startsWith("telegram:") || parts.size != 2) return@mapNotNull null
                    val text = runCatching { com.nuvio.tv.ui.screens.player.nachosLocalSubtitle(sub.url)?.toString(Charsets.UTF_8) }.getOrNull()
                        ?: return@mapNotNull null
                    Triple("tg:${parts[0]}:${parts[1]}", sub.label.orEmpty(), text)
                }
                nachosSubtitles.get().shareTelegram(lookup, items)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                emptySet()
            }
            val reRanked = if (shared.isNotEmpty()) {
                runCatching { nachosSubtitles.get().search(lookup, NACHOS_LANGUAGES, evidence, auto) }.getOrNull()?.takeIf { list -> list.isNotEmpty() }
            } else null
            val ownCopies = if (reRanked != null) {
                reRankedDone.set(true)
                builtIn.set(reRanked)
                // Only what the system didn't keep stays as this TV's own copy.
                found.filterNot { sub -> "tg:" + sub.id.removePrefix("telegram:") in shared }
            } else found
            fromTelegram.set(ownCopies)
            if (onSubtitlesEmitted != null) {
                withContext(Dispatchers.Main.immediate) { onSubtitlesEmitted.invoke(builtIn.get() + ownCopies + fromAddons.get()) }
            }
            ownCopies
        }
        val addonResults = fetchFromAddons(type, id, videoId, videoHash, videoSize, filename, onProgress) { list ->
            fromAddons.set(list)
            onSubtitlesEmitted?.invoke(builtIn.get() + fromTelegram.get() + list)
        }
        builtInJob.await()
        val telegram = telegramJob.await()
        // The built-in list may have been asked for again with the Telegram subtitles in it.
        builtIn.get() + telegram + addonResults
    }

    /** (IMDb id, IMDb video id) for a media-server title: "tt123" / "tt123:1:2" for an episode. */
    private suspend fun serverTitleOnImdb(id: String, videoId: String?): Pair<String, String?>? {
        val ref = ServerItemRef.parse(id) ?: ServerItemRef.parse(videoId) ?: return null
        val details = serverCatalog.get().details(ref)
        // A library scanned by TMDB only has that number; it is turned into the IMDb id by the caller.
        val imdb = details.externalIds.imdb?.takeIf { it.startsWith("tt") }
            ?: details.externalIds.tmdb?.toString()?.toIntOrNull()?.let { "tmdb:$it" }
            ?: return null
        if (videoId == null || videoId == id) return imdb to imdb
        val video = details.meta.videos.firstOrNull { it.id == videoId }
        val season = video?.season
        val episode = video?.episode
        return if (season != null && episode != null) imdb to "$imdb:$season:$episode" else imdb to imdb
    }

    private suspend fun fetchFromAddons(
        type: String,
        id: String,
        videoId: String?,
        videoHash: String?,
        videoSize: Long?,
        filename: String?,
        onProgress: ((completed: Int, total: Int, addonName: String?) -> Unit)?,
        onSubtitlesEmitted: ((List<Subtitle>) -> Unit)?
    ): List<Subtitle> = withContext(Dispatchers.IO) {
        val requestType = canonicalSubtitleType(type)
        val startedAtMs = System.currentTimeMillis()
        Log.d(TAG, "Fetching subtitles for type=$requestType, id=$id, videoId=$videoId")
        
        // Get installed addons
        val addons = try {
            addonRepository.getInstalledAddons().first().enabledAddons()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to get installed addons", e)
            return@withContext emptyList()
        }

        // Filter addons that support subtitles resource
        val subtitleAddons = addons.filter { addon ->
            addon.resources.any { resource ->
                isSubtitleResource(resource.name) && supportsType(addon, resource, requestType, id)
            }
        }
        
        Log.d(TAG, "Found ${subtitleAddons.size} subtitle addons: ${subtitleAddons.map { it.name }}")

        if (subtitleAddons.isEmpty()) {
            return@withContext emptyList()
        }

        val total = subtitleAddons.size
        val completedCount = AtomicInteger(0)
        onProgress?.invoke(0, total, null)

        val accumulatedSubtitles = java.util.Collections.synchronizedList(mutableListOf<Subtitle>())

        // Fetch subtitles from all addons in parallel and stream results immediately
        val result = supervisorScope {
            subtitleAddons.map { addon ->
                async {
                    val addonStartMs = System.currentTimeMillis()
                    val subtitles = try {
                        withTimeoutOrNull(PER_ADDON_TIMEOUT_MS) {
                            fetchSubtitlesFromAddon(addon, type, id, videoId, videoHash, videoSize, filename)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.e(TAG, "Exception fetching subtitles from ${addon.name}", e)
                        emptyList()
                    }
                    onProgress?.invoke(completedCount.incrementAndGet(), total, addon.displayName)
                    if (!subtitles.isNullOrEmpty()) {
                        val snapshot = synchronized(accumulatedSubtitles) {
                            accumulatedSubtitles.addAll(subtitles)
                            accumulatedSubtitles.toList()
                        }
                        if (onSubtitlesEmitted != null) {
                            withContext(Dispatchers.Main.immediate) {
                                onSubtitlesEmitted.invoke(snapshot)
                            }
                        }
                        Log.d(
                            TAG,
                            "Subtitle fetch done for addon=${addon.name} count=${subtitles.size} in ${System.currentTimeMillis() - addonStartMs}ms"
                        )
                        subtitles
                    } else {
                        if (subtitles == null) {
                            Log.w(
                                TAG,
                                "Subtitle fetch timed out for addon=${addon.name} after ${PER_ADDON_TIMEOUT_MS}ms"
                            )
                        }
                        emptyList()
                    }
                }
            }.awaitAll().flatten()
        }
        Log.d(
            TAG,
            "Subtitle fetch completed total=${result.size} fromAddons=${subtitleAddons.size} in ${System.currentTimeMillis() - startedAtMs}ms"
        )
        result
    }

    private fun canonicalSubtitleType(type: String): String {
        return if (type.equals("tv", ignoreCase = true)) "series" else type.lowercase()
    }
    
    private fun supportsType(addon: Addon, resource: com.nuvio.tv.domain.model.AddonResource, type: String, id: String): Boolean {
        // Check if type is supported (normalizing "tv" and "series" to be equivalent)
        if (resource.types.isNotEmpty()) {
            val reqType = canonicalSubtitleType(type)
            val matchesType = resource.types.any { resType ->
                canonicalSubtitleType(resType) == reqType
            }
            if (!matchesType) return false
        }
        
        // Check if id prefix is supported (check resource first, then fallback to addon top-level idPrefixes)
        val prefixes = resource.idPrefixes?.takeIf { it.isNotEmpty() }
            ?: addon.idPrefixes.takeIf { it.isNotEmpty() }
        if (prefixes != null && prefixes.isNotEmpty()) {
            return prefixes.any { prefix -> id.startsWith(prefix) }
        }
        
        return true
    }

    private fun isSubtitleResource(name: String): Boolean {
        return name.equals("subtitles", ignoreCase = true) ||
            name.equals("subtitle", ignoreCase = true)
    }
    
    private suspend fun fetchSubtitlesFromAddon(
        addon: Addon,
        type: String,
        id: String,
        videoId: String?,
        videoHash: String?,
        videoSize: Long?,
        filename: String?
    ): List<Subtitle> {
        val normalizedType = canonicalSubtitleType(type)
        val actualId: String = if (normalizedType == "series" && !videoId.isNullOrEmpty()) {
            videoId
        } else {
            videoId?.takeIf { it.isNotBlank() } ?: id
        }
        
        val encodedType = encodePathSegment(normalizedType)
        val encodedActualId = encodePathSegment(actualId)

        // Build the subtitle URL with optional extra parameters
        val rawBaseUrl = addon.baseUrl.trimEnd('/')
        val queryStart = rawBaseUrl.indexOf('?')
        val basePath = if (queryStart >= 0) rawBaseUrl.substring(0, queryStart).trimEnd('/') else rawBaseUrl
        val baseQuery = if (queryStart >= 0) rawBaseUrl.substring(queryStart) else ""
        val extraParams = buildExtraParams(videoHash, videoSize, filename)
        val subtitleUrl = if (extraParams.isNotEmpty()) {
            "$basePath/subtitles/$encodedType/$encodedActualId/$extraParams.json$baseQuery"
        } else {
            "$basePath/subtitles/$encodedType/$encodedActualId.json$baseQuery"
        }
        
        Log.d(TAG, "Fetching subtitles from ${addon.name}: $subtitleUrl")
        
        return try {
            when (val result = safeApiCall(context) { api.getSubtitles(subtitleUrl) }) {
                is NetworkResult.Success -> {
                    val subtitles = result.data.subtitles?.mapNotNull { dto ->
                        val url = dto.url?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                        val lang = dto.lang?.takeIf { it.isNotBlank() } ?: dto.language?.takeIf { it.isNotBlank() } ?: "und"
                        val subId = dto.id?.takeIf { it.isNotBlank() } ?: "$lang-${url.hashCode()}"
                        Subtitle(
                            id = subId,
                            url = url,
                            lang = lang,
                            addonName = addon.displayName,
                            addonLogo = addon.logo,
                            headers = dto.headers,
                            label = dto.label?.trim()?.takeIf { it.isNotBlank() }
                        )
                    } ?: emptyList()
                    
                    Log.d(TAG, "Got ${subtitles.size} subtitles from ${addon.name}")
                    subtitles
                }
                is NetworkResult.Error -> {
                    Log.e(TAG, "Failed to fetch subtitles from ${addon.name}: code=${result.code} message=${result.message}")
                    emptyList()
                }
                NetworkResult.Loading -> emptyList()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Exception fetching subtitles from ${addon.name}", e)
            emptyList()
        }
    }
    
    private fun buildExtraParams(
        videoHash: String?,
        videoSize: Long?,
        filename: String?
    ): String {
        val params = mutableListOf<String>()
        
        videoHash?.let { params.add("videoHash=$it") }
        videoSize?.let { params.add("videoSize=$it") }
        filename?.let {
            params.add("filename=${encodePathSegment(it)}")
        }
        
        return if (params.isNotEmpty()) {
            params.joinToString("&")
        } else {
            ""
        }
    }

    private fun encodePathSegment(value: String): String {
        return java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20")
    }

    private fun String?.isNullOfBlank(): Boolean = this == null || this.isBlank()
}
