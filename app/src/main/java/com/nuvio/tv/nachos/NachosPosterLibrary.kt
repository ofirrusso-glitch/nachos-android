package com.nuvio.tv.nachos

import android.content.Context
import org.json.JSONObject

/**
 * The posters the owner made in the dashboard and put in use: "movie:tmdb:603" → language → address.
 * They come before any other poster, in their own language only.
 */
object NachosPosterLibrary {
    private const val FILE = "nachos_poster_library"
    @Volatile private var items: Map<String, Map<String, String>> = emptyMap()
    @Volatile var version: String = ""
        private set

    fun load(context: Context) {
        val saved = prefs(context).getString("list", null) ?: return
        runCatching { read(JSONObject(saved)) }
    }

    /** [answer]: what nachos_posters_in_use sent; without "items" nothing changed. */
    fun set(context: Context, answer: String, address: (String) -> String) {
        val j = JSONObject(answer)
        val list = j.optJSONObject("items") ?: return
        val clean = JSONObject()
        for (title in list.keys()) {
            val langs = list.optJSONObject(title) ?: continue
            val out = JSONObject()
            for (l in langs.keys()) langs.optString(l).takeIf { PATH.matches(it) && ".." !in it }?.let { out.put(l, address(it)) }
            if (out.length() > 0) clean.put(title, out)
        }
        val kept = JSONObject().put("version", j.optString("version")).put("items", clean)
        prefs(context).edit().putString("list", kept.toString()).apply()
        read(kept)
    }

    fun poster(title: String?, language: String): String? = title?.let { items[it]?.get(language) }

    fun has(language: String): Boolean = items.values.any { language in it }

    private fun read(j: JSONObject) {
        val list = j.optJSONObject("items") ?: JSONObject()
        items = list.keys().asSequence().associateWith { t ->
            val langs = list.getJSONObject(t)
            langs.keys().asSequence().associateWith { langs.getString(it) }
        }
        version = j.optString("version")
    }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    private val PATH = Regex("^[A-Za-z0-9._/-]{1,300}$")
}
