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

    fun load(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val saved = prefs.getString(TMDB, null)
        if (!saved.isNullOrBlank()) tmdb = saved
        mdbList = prefs.getString(MDBLIST, "").orEmpty()
    }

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
