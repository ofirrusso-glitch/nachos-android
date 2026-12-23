package com.nuvio.tv.nachos

import com.nuvio.tv.core.profile.ProfileManager
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.sync.withPermit

/** The app's language for movie data: "he" (Hebrew) unless the app is set to English. */
fun nachosAppLanguage(): String {
    val tag = com.nuvio.tv.LocaleCache.localeTag.takeIf { it != com.nuvio.tv.LocaleCache.UNSET }
        ?: java.util.Locale.getDefault().language
    return if (tag.startsWith("en", ignoreCase = true)) "en" else "he"
}

/**
 * Resources in the app's own language. The application context keeps the device's language, so
 * text made outside a screen (Home's own rows, collection names) would otherwise come out in English.
 */
fun nachosLocalized(context: android.content.Context): android.content.Context {
    val locale = if (nachosAppLanguage() == "he") java.util.Locale("iw") else java.util.Locale.ENGLISH
    val config = android.content.res.Configuration(context.resources.configuration)
    config.setLocale(locale)
    return context.createConfigurationContext(config)
}

/**
 * Nachos kids profiles: while one is active, Home shows only children's rows, Live TV is hidden,
 * and a title opens only when its age rating is one for children. A title without a known rating
 * stays closed (it's safer to ask an adult than to guess).
 */
@Singleton
class NachosKids @Inject constructor(profileManager: ProfileManager) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val active: StateFlow<Boolean> = combine(profileManager.profiles, profileManager.activeProfileId) { profiles, id ->
        profiles.firstOrNull { it.id == id }?.isKids == true
    }.stateIn(scope, SharingStarted.Eagerly, profileManager.activeProfile?.isKids == true)

    private val ratingCache = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    /**
     * Only titles rated for children (TMDB's US rating, or the server's own rating). Unknown ratings
     * are left out. Used for search results in a kids profile.
     */
    suspend fun filterForKids(items: List<com.nuvio.tv.domain.model.MetaPreview>): List<com.nuvio.tv.domain.model.MetaPreview> =
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            val gate = kotlinx.coroutines.sync.Semaphore(8)
            kotlinx.coroutines.coroutineScope {
                items.map { item ->
                    async { if (gate.withPermit { isForKids(item) }) item else null }
                }.awaitAll().filterNotNull()
            }
        }

    private fun isForKids(item: com.nuvio.tv.domain.model.MetaPreview): Boolean {
        item.ageRating?.takeIf { it.isNotBlank() }?.let { r -> if (known(r)) return allows(r) }
        val series = item.rawType == "series" || item.rawType == "tv"
        val key = (if (series) "tv:" else "movie:") + item.id
        ratingCache[key]?.let { return it }
        // No rating anywhere: children's genres only (animation, family, kids).
        val result = runCatching { tmdbRating(series, item.id, item.imdbId) }.getOrNull()?.takeIf { it.isNotBlank() }?.let(::allows)
            ?: item.genres.any { g -> KIDS_GENRES.any { g.contains(it, ignoreCase = true) } }
        ratingCache[key] = result
        return result
    }

    /** The title's US age rating from TMDB (found by its TMDB or IMDb id). */
    private fun tmdbRating(series: Boolean, id: String, imdbId: String?): String? {
        val key = java.net.URLEncoder.encode(NachosKeys.tmdb, "UTF-8")
        var tmdb = id.removePrefix("tmdb:").substringBefore(':').toIntOrNull()
        val imdb = imdbId?.takeIf { it.startsWith("tt") } ?: id.substringBefore(':').takeIf { it.startsWith("tt") }
        if (tmdb == null && imdb != null) {
            val found = get("https://api.themoviedb.org/3/find/$imdb?api_key=$key&external_source=imdb_id") ?: return null
            tmdb = found.optJSONArray(if (series) "tv_results" else "movie_results")?.optJSONObject(0)?.optInt("id")?.takeIf { it > 0 }
        }
        tmdb ?: return null
        return if (series) {
            val r = get("https://api.themoviedb.org/3/tv/$tmdb/content_ratings?api_key=$key")?.optJSONArray("results") ?: return null
            (0 until r.length()).map { r.getJSONObject(it) }.firstOrNull { it.optString("iso_3166_1") == "US" }?.optString("rating")
        } else {
            val r = get("https://api.themoviedb.org/3/movie/$tmdb/release_dates?api_key=$key")?.optJSONArray("results") ?: return null
            val us = (0 until r.length()).map { r.getJSONObject(it) }.firstOrNull { it.optString("iso_3166_1") == "US" } ?: return null
            val dates = us.optJSONArray("release_dates") ?: return null
            (0 until dates.length()).map { dates.getJSONObject(it).optString("certification") }.firstOrNull { it.isNotBlank() }
        }
    }

    private fun get(url: String): org.json.JSONObject? {
        val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        return try {
            c.connectTimeout = 6_000
            c.readTimeout = 8_000
            if (c.responseCode != 200) null else org.json.JSONObject(c.inputStream.bufferedReader().use { it.readText() })
        } catch (e: Exception) {
            null
        } finally {
            c.disconnect()
        }
    }

    companion object {
        fun known(ageRating: String): Boolean = NachosKidsRatings.known(ageRating)
        fun allows(ageRating: String?): Boolean = NachosKidsRatings.allows(ageRating)
        val KIDS_GENRES get() = NachosKidsRatings.KIDS_GENRES
    }
}

@EntryPoint
@InstallIn(SingletonComponent::class)
interface NachosKidsEntryPoint {
    fun nachosKids(): NachosKids
    fun nachosHomeCatalog(): NachosHomeCatalog
    fun nachosRecommendations(): NachosRecommendations
    fun nachosCollections(): NachosCollections
    fun nachosHistorySync(): NachosHistorySync
    fun nachosTitleCards(): NachosTitleCards
    fun serverMatcher(): com.nuvio.tv.data.mediaserver.ServerMatcher
}
