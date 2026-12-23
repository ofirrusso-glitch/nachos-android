package com.nuvio.tv.nachos

import android.content.Context
import com.nuvio.tv.BuildConfig

/**
 * Nachos: the movie-database (TMDB) key. It comes from the owner's dashboard with the account's
 * settings, so builds without a TMDB_API_KEY secret still get Hebrew titles, cast photos and
 * artwork. A key inside an app can be read out of it; TMDB keys are made for apps, and the owner
 * can replace it in the dashboard at any time.
 */
object NachosKeys {
    private const val FILE = "nachos_keys"
    private const val TMDB = "tmdb"

    /**
     * BetterPosters with genre and rating on the poster ("poster"; "poster-n" had neither).
     * Titles without an IMDb id fall back to their TMDB id (CustomPosterUrlResolver).
     */
    const val DEFAULT_POSTER_PATTERN = "https://btttr.cc/poster/imdb/poster-default/{imdb_id}.jpg?fallback=true"
    private const val MDBLIST = "mdblist"

    @Volatile
    var tmdb: String = BuildConfig.TMDB_API_KEY
        private set

    /** The owner's MDBList key (curated lists); empty: none. */
    @Volatile
    var mdbList: String = ""
        private set

    /** Telegram (subtitles from the person's own Telegram account): app id/hash and channels. */
    @Volatile var telegramApiId: Int = 0
        private set
    @Volatile var telegramApiHash: String = ""
        private set
    @Volatile var telegramChannels: List<String> = emptyList()
        private set

    /** The Home screen the owner published (dashboard → Home); null: the built-in one. */
    /** Collections show every title of their lists, also ones that aren't on the media server (dashboard → Home screen). */
    @Volatile var allCollectionTitles: Boolean = false
        private set

    fun setCollectionTitles(context: Context, wanted: String) {
        allCollectionTitles = wanted == "all"
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean("collection_titles_all", allCollectionTitles).apply()
    }

    val homeLayout = kotlinx.coroutines.flow.MutableStateFlow<NachosHomeLayout?>(null)

    /** Saves the published Home layout; true when it changed (a new version). */
    fun setHomeLayout(context: Context, json: String?): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val clean = json?.takeIf { it.isNotBlank() && it != "null" }
        val before = prefs.getString(HOME_LAYOUT, null)
        if (before == clean) return false
        prefs.edit().apply { if (clean == null) remove(HOME_LAYOUT) else putString(HOME_LAYOUT, clean) }.apply()
        homeLayout.value = NachosHomeLayout.parse(clean)
        return true
    }

    fun load(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val saved = prefs.getString(TMDB, null)
        if (!saved.isNullOrBlank()) tmdb = saved
        mdbList = prefs.getString(MDBLIST, "").orEmpty()
        telegramApiId = prefs.getInt(TG_ID, 0)
        telegramApiHash = prefs.getString(TG_HASH, "").orEmpty()
        telegramChannels = parseChannels(prefs.getString(TG_CHANNELS, "").orEmpty())
        homeLayout.value = NachosHomeLayout.parse(prefs.getString(HOME_LAYOUT, null))
        allCollectionTitles = prefs.getBoolean("collection_titles_all", false)
        NachosPosterLibrary.load(context)
        NachosPosters.load(context)
        NachosDownloads.load(context)
    }

    /** Saves the dashboard's Telegram settings. */
    fun setTelegram(context: Context, apiId: String?, apiHash: String?, channels: String?) {
        val id = apiId?.trim()?.toIntOrNull()?.takeIf { it > 0 } ?: 0
        val hash = apiHash?.trim().orEmpty().takeIf { Regex("^[0-9a-fA-F]{16,64}$").matches(it) }.orEmpty()
        val list = channels.orEmpty()
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putInt(TG_ID, id).putString(TG_HASH, hash).putString(TG_CHANNELS, list).apply()
        telegramApiId = id
        telegramApiHash = hash
        telegramChannels = parseChannels(list)
    }

    /** "@subs_he, https://t.me/other  third" → ["subs_he", "other", "third"]. */
    fun parseChannels(text: String): List<String> = text.split(Regex("[\\s,;]+"))
        .map { it.trim().removePrefix("https://").removePrefix("http://").removePrefix("t.me/").removePrefix("@").substringBefore('/') }
        .filter { Regex("^[A-Za-z][A-Za-z0-9_]{3,31}$").matches(it) }
        .distinct()
        .take(20)

    private const val HOME_LAYOUT = "home_layout"
    private const val TG_ID = "telegram_api_id"
    private const val TG_HASH = "telegram_api_hash"
    private const val TG_CHANNELS = "telegram_channels"

    /** Saves the dashboard's MDBList key. Returns true when it changed. */
    fun setMdbList(context: Context, key: String?): Boolean {
        val clean = key?.trim().orEmpty()
        if (clean == mdbList) return false
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString(MDBLIST, clean).apply()
        mdbList = clean
        return true
    }

    /** Saves the dashboard's key; blank keeps the key the app was built with. */
    fun setTmdb(context: Context, key: String?) {
        val clean = key?.trim().orEmpty()
        val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        if (clean.isEmpty()) {
            prefs.edit().remove(TMDB).apply()
            tmdb = BuildConfig.TMDB_API_KEY
        } else {
            prefs.edit().putString(TMDB, clean).apply()
            tmdb = clean
        }
    }
}
