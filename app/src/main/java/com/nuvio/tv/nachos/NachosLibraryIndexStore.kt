package com.nuvio.tv.nachos

import android.content.Context
import com.nuvio.tv.core.tracking.TrackingExternalIds
import com.nuvio.tv.core.tracking.parseTrackingExternalIds
import com.nuvio.tv.data.mediaserver.LibraryIndexStore
import com.nuvio.tv.data.mediaserver.ServerIndexEntry
import com.nuvio.tv.data.mediaserver.ServerMediaKind
import com.nuvio.tv.data.mediaserver.catalogIds
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import org.json.JSONArray

/**
 * What each library on the media server holds (ids, names, year), kept between runs of the app. Home,
 * the search and the collections all start from this list, and reading a whole library from the server
 * at every start was what they waited for.
 */
@Singleton
class NachosLibraryIndexStore internal constructor(private val folder: File) : LibraryIndexStore {
    @Inject constructor(@ApplicationContext context: Context) : this(File(context.filesDir, "nachos_libraries"))

    private fun file(key: String) = File(folder, MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).take(12).joinToString("") { "%02x".format(it) } + ".txt")

    override fun read(key: String): Pair<List<ServerIndexEntry>, Long>? = runCatching {
        val file = file(key)
        if (!file.exists()) return null
        file.bufferedReader().useLines { lines ->
            val all = lines.iterator()
            val (version, madeAt) = all.next().split(' ')
            if (version != VERSION) return null
            val entries = ArrayList<ServerIndexEntry>()
            while (all.hasNext()) {
                val j = JSONArray(all.next())
                val ids = j.getJSONArray(1)
                val names = j.getJSONArray(4)
                entries += ServerIndexEntry(
                    itemId = j.getString(0),
                    ids = (0 until ids.length()).fold(TrackingExternalIds()) { sum, i -> sum.mergeMissing(parseTrackingExternalIds(ids.getString(i))) },
                    year = j.getInt(2).takeIf { it > 0 },
                    kind = when (j.getString(3)) { "m" -> ServerMediaKind.MOVIE; "s" -> ServerMediaKind.SERIES; else -> null },
                    names = (0 until names.length()).map(names::getString)
                )
            }
            entries to madeAt.toLong()
        }
    }.getOrNull()

    override fun write(key: String, entries: List<ServerIndexEntry>, madeAt: Long) {
        runCatching {
            folder.mkdirs()
            // Libraries that haven't been read for a month belong to a server that is gone.
            folder.listFiles()?.forEach { if (madeAt - it.lastModified() > 30L * 24 * 3_600_000) it.delete() }
            val file = file(key)
            val next = File(file.path + ".part")
            next.bufferedWriter().use { out ->
                out.write("$VERSION $madeAt\n")
                entries.forEach { e ->
                    val kind = when (e.kind) { ServerMediaKind.MOVIE -> "m"; ServerMediaKind.SERIES -> "s"; else -> "" }
                    out.write(JSONArray().put(e.itemId).put(JSONArray(e.ids.catalogIds())).put(e.year ?: 0).put(kind).put(JSONArray(e.names)).toString())
                    out.write("\n")
                }
            }
            if (!next.renameTo(file)) { next.copyTo(file, overwrite = true); next.delete() }
        }
    }

    private companion object { const val VERSION = "1" }
}
