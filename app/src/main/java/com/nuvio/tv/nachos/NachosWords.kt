package com.nuvio.tv.nachos

import org.json.JSONArray
import org.json.JSONObject

/**
 * Names and descriptions the owner wrote in the dashboard, in the app's language. Each thing has its
 * plain "title" / "description", and may have "titles" / "descriptions" by language ({"he", "en"}).
 * The app's language wins when it has words; otherwise the plain ones, never nothing.
 */
object NachosWords {
    /** The non-empty texts by language, cut to [max]. */
    fun byLanguage(o: JSONObject?, key: String, max: Int): Map<String, String> {
        val words = o?.optJSONObject(key) ?: return emptyMap()
        return LANGUAGES.mapNotNull { l -> clean(words, l, max)?.let { l to it } }.toMap()
    }

    /** One text; a JSON null counts as none (optString would say "null"). */
    fun clean(o: JSONObject, key: String, max: Int): String? =
        (o.opt(key) as? String)?.trim()?.take(max)?.ifBlank { null }

    /**
     * The owner's published collections with every name in [language]: collections, cards and the lists
     * inside them. Everything else stays as it was sent.
     */
    fun collectionsIn(json: String, language: String): String {
        val collections = JSONArray(json)
        forEachObject(collections) { c ->
            rename(c, language)
            forEachObject(c.optJSONArray("folders")) { folderIn(it, language, 1) }
        }
        return collections.toString()
    }

    /** A card, its lists and the cards inside it. */
    private fun folderIn(f: JSONObject, language: String, level: Int) {
        rename(f, language)
        (byLanguage(f, "descriptions", 600)[language] ?: clean(f, "description", 600))?.let { f.put("description", it) }
        forEachObject(f.optJSONArray("sources")) { rename(it, language) }
        if (level < 5) forEachObject(f.optJSONArray("folders")) { folderIn(it, language, level + 1) }
    }

    private fun rename(o: JSONObject, language: String) {
        byLanguage(o, "titles", 200)[language]?.let { o.put("title", it) }
    }

    private inline fun forEachObject(list: JSONArray?, act: (JSONObject) -> Unit) {
        for (i in 0 until (list?.length() ?: 0)) list?.optJSONObject(i)?.let(act)
    }

    private val LANGUAGES = listOf("he", "en")
}
