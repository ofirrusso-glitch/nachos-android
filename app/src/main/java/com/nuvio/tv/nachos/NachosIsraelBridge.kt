package com.nuvio.tv.nachos

import android.util.Log
import com.nuvio.tv.domain.model.Addon
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.Normalizer
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Nachos: Israeli titles opened from TMDB rows (IMDb / TMDB ids) find their episodes in add-ons that
 * have their own ids, such as the Israel TV add-on (Kan, Reshet 13, Keshet 12). Those add-ons only
 * answer for their own ids, so this looks the title up by its Hebrew (and English) name in the
 * add-on's own search, takes an exact name match, finds the same season and episode in its
 * episode list, and returns that add-on's id for it. The streams then come from the add-on as usual.
 */
object NachosIsraelBridge {
    private const val TAG = "NachosIsraelBridge"
    const val ISRAEL_TV_ID = "io.github.israeltv2.israel-tv"
    private val NIQQUD = Regex("[\u0591-\u05C7]")
    private val QUOTES = Regex("[\u05F3\u05F4'\"`\u2018\u2019\u201C\u201D]")
    private val NON_WORD = Regex("[^\\p{L}\\p{N}]+")
    private val names = ConcurrentHashMap<String, List<String>>()
    private val found = ConcurrentHashMap<String, String>()

    /** Add-ons that play their own titles and can be searched (catalog with a "search" extra). */
    fun candidates(addons: List<Addon>, type: String): List<Pair<Addon, List<String>>> = addons.mapNotNull { addon ->
        if (addon.resources.none { it.name.equals("stream", true) } || addon.resources.none { it.name.equals("meta", true) }) return@mapNotNull null
        // Add-ons that already answer IMDb / TMDB ids don't need this. Israel TV answers them only
        // for the shows it matched itself, so the others are looked up here by name.
        if (addon.id != ISRAEL_TV_ID) {
            if (addon.idPrefixes.any { it == "tt" || it.startsWith("tmdb") }) return@mapNotNull null
            if (addon.resources.any { r -> r.name.equals("stream", true) && r.idPrefixes.orEmpty().any { it == "tt" || it.startsWith("tmdb") } }) return@mapNotNull null
        }
        // Search is per row in some add-ons (Israel TV: Kan 11, Reshet 13, Keshet 12…), so every row is asked.
        val catalogs = addon.catalogs.filter { c -> c.apiType == type && c.extra.any { it.name.equals("search", true) } }
            .map { it.id }.distinct()
        if (catalogs.isEmpty()) return@mapNotNull null
        addon to catalogs
    }

    fun normalize(text: String?): String {
        if (text.isNullOrBlank()) return ""
        var t = Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase()
        t = NIQQUD.replace(t, "")
        t = QUOTES.replace(t, "")
        return NON_WORD.replace(t, " ").trim().replace(Regex("\\s+"), " ")
    }

    /** The add-on's own video id for [videoId] ("tt…", "tt…:s:e" or "tmdb:…:s:e"), or null. */
    suspend fun resolve(addon: Addon, catalogIds: List<String>, type: String, videoId: String, tmdbId: String?): String? = withContext(Dispatchers.IO) {
        val parts = videoId.split(':')
        val season = if (type == "series") parts.getOrNull(parts.size - 2)?.toIntOrNull() else null
        val episode = if (type == "series") parts.lastOrNull()?.toIntOrNull() else null
        if (type == "series" && (season == null || episode == null)) return@withContext null
        val cacheKey = "${addon.baseUrl}|$type|$videoId"
        found[cacheKey]?.let { return@withContext it.ifEmpty { null } }
        val wanted = titleNames(type, tmdbId ?: return@withContext null)
        if (wanted.isEmpty()) return@withContext null
        val base = addon.baseUrl.trimEnd('/').substringBefore('?')
        val query = addon.baseUrl.substringAfter('?', "").let { if (it.isEmpty()) "" else "?$it" }
        var result: String? = null
        val keys = wanted.map(::normalize).filter { it.isNotEmpty() }.toSet()
        // Each name is searched in every row at once; the first row that has the show wins.
        val matches = LinkedHashSet<String>()
        for (name in wanted.take(3)) {
            val pages = kotlinx.coroutines.coroutineScope {
                catalogIds.map { catalogId ->
                    async { runCatching { get("$base/catalog/$type/${enc(catalogId)}/search=${enc(name)}.json$query") }.getOrNull() }
                }.map { it.await() }
            }
            for (search in pages) {
                val metas = search?.optJSONArray("metas") ?: continue
                val all = (0 until metas.length()).map { metas.getJSONObject(it) }
                // The same name; otherwise a name that starts with it ("הבורר" / "הבורר - העונה החדשה").
                val match = all.firstOrNull { normalize(it.optString("name")) in keys }
                    ?: all.firstOrNull { m ->
                        val n = normalize(m.optString("name"))
                        keys.any { k -> k.length >= 4 && (n.startsWith("$k ") || k.startsWith("$n ")) }
                    } ?: continue
                match.optString("id").takeIf { it.isNotEmpty() }?.let { matches += it }
            }
            if (matches.isNotEmpty()) break
        }
        for (id in matches) {
            if (type != "series") { result = id; break }
            val meta = runCatching { get("$base/meta/$type/${enc(id)}.json$query") }.getOrNull()?.optJSONObject("meta") ?: continue
            val videos = meta.optJSONArray("videos") ?: continue
            result = (0 until videos.length()).map { videos.getJSONObject(it) }
                .firstOrNull { v -> v.optInt("season", -1) == season && (v.optInt("episode", -1) == episode || v.optInt("number", -1) == episode) }
                ?.optString("id")?.ifEmpty { null }
            if (result != null) break
        }
        found[cacheKey] = result.orEmpty()
        result
    }

    /** Hebrew, English and original names of a TMDB title (Hebrew first). */
    private fun titleNames(type: String, tmdbId: String): List<String> {
        val key = "$type:$tmdbId"
        names[key]?.let { return it }
        val kind = if (type == "series") "tv" else "movie"
        val out = LinkedHashSet<String>()
        for (lang in listOf("he-IL", "en-US")) {
            val d = runCatching {
                get("https://api.themoviedb.org/3/$kind/$tmdbId?api_key=${enc(NachosKeys.tmdb)}&language=$lang")
            }.getOrNull() ?: continue
            listOf("name", "title", "original_name", "original_title").forEach { k ->
                d.optString(k).takeIf { it.isNotBlank() }?.let { out += it }
            }
        }
        return out.toList().also { if (it.isNotEmpty()) names[key] = it }
    }

    private fun get(url: String): JSONObject? {
        val c = URL(url).openConnection() as HttpURLConnection
        return try {
            c.connectTimeout = 8_000
            c.readTimeout = 12_000
            c.setRequestProperty("Accept", "application/json")
            if (c.responseCode != 200) null else JSONObject(c.inputStream.bufferedReader().use { it.readText() })
        } catch (e: Exception) {
            Log.d(TAG, "Lookup failed: ${e.javaClass.simpleName}")
            null
        } finally {
            c.disconnect()
        }
    }

    private fun enc(v: String) = URLEncoder.encode(v, "UTF-8").replace("+", "%20")
}
