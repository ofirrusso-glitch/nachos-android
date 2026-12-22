package com.nuvio.tv.nachos

import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONArray
import org.json.JSONObject

/** The titles of a Home row as they last came, before narrowing to the media server (that list can change since). */
class NachosRowContent(val items: List<MetaPreview>, val hasMore: Boolean, val at: Long, val name: String? = null)

/** Home's rows between two runs of the app, so Home opens with them and reads them again meanwhile. */
class NachosRowStore(private val folder: File) {
    private val memory = ConcurrentHashMap<String, NachosRowContent>()

    private fun file(key: String) = File(folder, MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).take(12).joinToString("") { "%02x".format(it) } + ".json")

    fun read(key: String): NachosRowContent? = memory[key] ?: runCatching {
        val file = file(key)
        if (!file.exists()) return null
        val j = JSONObject(file.readText())
        val items = j.getJSONArray("items")
        NachosRowContent((0 until items.length()).map { item(items.getJSONObject(it)) }, j.optBoolean("more"), j.getLong("at"), j.optString("name").ifEmpty { null })
    }.getOrNull()?.also { memory[key] = it }

    fun write(key: String, row: NachosRowContent) {
        memory[key] = row
        runCatching {
            folder.mkdirs()
            folder.listFiles()?.forEach { if (row.at - it.lastModified() > 14L * 24 * 3_600_000) it.delete() }
            val text = JSONObject().put("at", row.at).put("more", row.hasMore).put("name", row.name.orEmpty())
                .put("items", JSONArray().apply { row.items.forEach { put(json(it)) } }).toString()
            val file = file(key)
            val next = File(file.path + ".part")
            next.writeText(text)
            if (!next.renameTo(file)) { file.writeText(text); next.delete() }
        }
    }

    private fun json(m: MetaPreview) = JSONObject().apply {
        put("id", m.id); put("type", m.rawType); put("name", m.name)
        put("poster", m.poster); put("back", m.background); put("logo", m.logo); put("text", m.description)
        put("year", m.releaseInfo); put("day", m.released); put("score", m.imdbRating?.toDouble()); put("votes", m.voteCount)
        put("age", m.ageRating); put("imdb", m.imdbId)
        if (m.genres.isNotEmpty()) put("genres", JSONArray(m.genres))
    }

    private fun item(j: JSONObject): MetaPreview {
        fun text(name: String) = if (j.isNull(name)) null else j.optString(name).ifEmpty { null }
        val genres = j.optJSONArray("genres")
        return MetaPreview(
            id = j.getString("id"), type = ContentType.fromString(j.getString("type")), rawType = j.getString("type"), name = j.getString("name"),
            poster = text("poster"), posterShape = PosterShape.POSTER, background = text("back"), logo = text("logo"), description = text("text"),
            releaseInfo = text("year"), released = text("day"), imdbRating = if (j.isNull("score")) null else j.optDouble("score").toFloat(),
            voteCount = if (j.isNull("votes")) null else j.optInt("votes"), ageRating = text("age"), imdbId = text("imdb"),
            genres = genres?.let { g -> (0 until g.length()).map(g::getString) }.orEmpty()
        )
    }
}
