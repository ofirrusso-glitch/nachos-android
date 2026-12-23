package com.nuvio.tv.livetv.thumbs

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.util.Log
import android.util.LruCache
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import org.json.JSONObject

/**
 * Nachos: seek pictures from Jellyfin's own "trickplay" images, when the server has made them
 * (Jellyfin 10.9 and later: Dashboard → Libraries → enable trickplay image extraction). They come
 * ready-made, so they appear at once and cost this TV nothing; videos without them keep using the
 * pictures made on the TV (SeekThumbs).
 *
 * Jellyfin API: GET /Items?Ids={id}&Fields=Trickplay lists, per media source and width, the tile
 * size (TileWidth x TileHeight pictures of Width x Height each), ThumbnailCount and Interval (ms);
 * GET /Videos/{id}/Trickplay/{width}/{tile}.jpg returns one tile.
 */
internal object JellyfinTrickplay {
    private const val TAG = "JellyfinTrickplay"
    private val VIDEO_PATH = Regex("(?i)^(https?://.+?)/videos/([0-9a-f-]{32,36})/")

    private class Info(
        val base: String, val itemId: String, val token: String, val mediaSourceId: String?,
        val width: Int, val thumbW: Int, val thumbH: Int, val cols: Int, val rows: Int,
        val count: Int, val intervalMs: Long
    )

    private val infos = ConcurrentHashMap<SeekThumbs.Owner, Info>()
    private val preparing = ConcurrentHashMap<SeekThumbs.Owner, String>()
    /** Which video's answer is still awaited. */
    private val waiting = ConcurrentHashMap<SeekThumbs.Owner, String>()
    private val tiles = LruCache<String, ByteArray>(8)
    private val frames = object : LruCache<String, Bitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val loading = ConcurrentHashMap.newKeySet<String>()
    private val pool = Executors.newFixedThreadPool(2) { r -> Thread(r, "Trickplay").apply { isDaemon = true } }

    /** Looks for trickplay images for [url] (a Jellyfin video address); does nothing for others. */
    fun prepare(owner: SeekThumbs.Owner, url: String, onReady: () -> Unit) {
        val m = VIDEO_PATH.find(url)
        val token = queryValue(url, "api_key") ?: queryValue(url, "ApiKey")
        if (m == null || token == null || m.groupValues[1].endsWith("/emby", ignoreCase = true)) {
            clear(owner)
            return
        }
        val key = m.groupValues[1] + "|" + m.groupValues[2]
        if (preparing[owner] == key) return
        preparing[owner] = key
        infos.remove(owner)
        waiting[owner] = key
        val base = m.groupValues[1]
        val itemId = m.groupValues[2]
        val mediaSourceId = queryValue(url, "mediaSourceId") ?: queryValue(url, "MediaSourceId")
        pool.execute {
            val info = runCatching { fetchInfo(base, itemId, token, mediaSourceId) }
                .onFailure { Log.d(TAG, "No trickplay: ${it.javaClass.simpleName}") }
                .getOrNull()
            waiting.remove(owner, key)
            if (info != null && preparing[owner] == key) {
                infos[owner] = info
                onReady()
                prefetch(info, key) { preparing[owner] == key }
            }
        }
    }

    fun clear(owner: SeekThumbs.Owner) {
        preparing.remove(owner)
        waiting.remove(owner)
        infos.remove(owner)
    }

    fun asking(owner: SeekThumbs.Owner): Boolean = waiting.containsKey(owner)

    fun ready(owner: SeekThumbs.Owner): Boolean = infos.containsKey(owner)

    /** The picture for [positionMs] if it's loaded; otherwise starts loading it and returns null. */
    fun frame(owner: SeekThumbs.Owner, positionMs: Long, onLoaded: () -> Unit): Bitmap? {
        val info = infos[owner] ?: return null
        val index = (positionMs / info.intervalMs).toInt().coerceIn(0, info.count - 1)
        val frameKey = "${info.itemId}|${info.width}|$index"
        frames.get(frameKey)?.let { return it }
        if (loading.add(frameKey)) pool.execute {
            try {
                val perTile = info.cols * info.rows
                val tile = index / perTile
                val within = index % perTile
                val tileKey = "${info.itemId}|${info.width}|$tile"
                val bytes = tileBytes(info, tile)
                if (bytes != null) {
                    val x = (within % info.cols) * info.thumbW
                    val y = (within / info.cols) * info.thumbH
                    val decoder = if (android.os.Build.VERSION.SDK_INT >= 31) BitmapRegionDecoder.newInstance(bytes, 0, bytes.size)
                        else @Suppress("DEPRECATION") BitmapRegionDecoder.newInstance(bytes, 0, bytes.size, false)
                    val bitmap = decoder?.let { d ->
                        try {
                            val rect = Rect(x, y, (x + info.thumbW).coerceAtMost(d.width), (y + info.thumbH).coerceAtMost(d.height))
                            if (rect.width() <= 0 || rect.height() <= 0) null
                            else d.decodeRegion(rect, BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 })
                        } finally { d.recycle() }
                    }
                    if (bitmap != null) {
                        frames.put(frameKey, bitmap)
                        onLoaded()
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "Tile not loaded: ${e.javaClass.simpleName}")
            } finally {
                loading.remove(frameKey)
            }
        }
        return null
    }

    /** Tiles are kept on disk (the app's cache), so seeking finds them without the network. */
    private val diskDir: java.io.File? by lazy {
        System.getProperty("java.io.tmpdir")?.let { java.io.File(it, "trickplay") }?.takeIf { it.isDirectory || it.mkdirs() }
    }

    private fun tileFile(info: Info, tile: Int): java.io.File? =
        diskDir?.let { java.io.File(it, "${info.itemId}_${info.width}_$tile.jpg") }

    private fun tileBytes(info: Info, tile: Int): ByteArray? {
        val tileKey = "${info.itemId}|${info.width}|$tile"
        tiles.get(tileKey)?.let { return it }
        val file = tileFile(info, tile)
        val bytes = file?.takeIf { it.isFile && it.length() > 0 }?.let { runCatching { it.readBytes() }.getOrNull() }
            ?: download(tileUrl(info, tile))?.also { b -> file?.let { f -> runCatching { f.writeBytes(b) } } }
        bytes?.let { tiles.put(tileKey, it) }
        return bytes
    }

    /**
     * Nachos: as soon as the video starts, every tile is fetched in the background (one at a
     * time, the first ones first), so the seek pictures are already there when the person seeks.
     * Old tiles beyond about 150 MB are removed.
     */
    private fun prefetch(info: Info, key: String, stillWanted: () -> Boolean) {
        val perTile = info.cols * info.rows
        val tileCount = (info.count + perTile - 1) / perTile
        Thread({
            trimDisk()
            for (tile in 0 until tileCount) {
                if (!stillWanted()) return@Thread
                val file = tileFile(info, tile) ?: return@Thread
                if (file.isFile && file.length() > 0) continue
                runCatching { download(tileUrl(info, tile))?.let { file.writeBytes(it) } }
                    .onFailure { Log.d(TAG, "Prefetch stopped: ${it.javaClass.simpleName}"); return@Thread }
            }
        }, "TrickplayPrefetch").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }.start()
    }

    private fun trimDisk() {
        val dir = diskDir ?: return
        val files = dir.listFiles()?.sortedBy { it.lastModified() } ?: return
        var total = files.sumOf { it.length() }
        for (f in files) {
            if (total <= 150L * 1024 * 1024) break
            total -= f.length()
            f.delete()
        }
    }

    private fun fetchInfo(base: String, itemId: String, token: String, mediaSourceId: String?): Info? {
        val text = download("$base/Items?Ids=$itemId&Fields=Trickplay&api_key=${enc(token)}")?.toString(Charsets.UTF_8) ?: return null
        val item = JSONObject(text).optJSONArray("Items")?.optJSONObject(0) ?: return null
        val trick = item.optJSONObject("Trickplay") ?: return null
        val sourceKey = mediaSourceId?.takeIf { trick.has(it) } ?: trick.keys().asSequence().firstOrNull() ?: return null
        val byWidth = trick.optJSONObject(sourceKey) ?: return null
        // The width closest to 320 pixels: sharp enough for the preview, small to download.
        val width = byWidth.keys().asSequence().mapNotNull { it.toIntOrNull() }.minByOrNull { kotlin.math.abs(it - 320) } ?: return null
        val t = byWidth.optJSONObject(width.toString()) ?: return null
        val count = t.optInt("ThumbnailCount")
        val interval = t.optLong("Interval")
        if (count <= 0 || interval <= 0) return null
        return Info(
            base = base, itemId = itemId, token = token, mediaSourceId = sourceKey,
            width = width, thumbW = t.optInt("Width", width), thumbH = t.optInt("Height"),
            cols = t.optInt("TileWidth", 10).coerceAtLeast(1), rows = t.optInt("TileHeight", 10).coerceAtLeast(1),
            count = count, intervalMs = interval
        ).takeIf { it.thumbH > 0 }
    }

    private fun tileUrl(info: Info, tile: Int): String =
        "${info.base}/Videos/${info.itemId}/Trickplay/${info.width}/$tile.jpg?api_key=${enc(info.token)}" +
            (info.mediaSourceId?.let { "&mediaSourceId=${enc(it)}" } ?: "")

    private fun download(url: String): ByteArray? {
        val c = URL(url).openConnection() as HttpURLConnection
        return try {
            c.connectTimeout = 8_000
            c.readTimeout = 15_000
            c.instanceFollowRedirects = false
            if (c.responseCode != 200) null else c.inputStream.use { it.readBytes() }
        } finally {
            c.disconnect()
        }
    }

    private fun enc(v: String) = URLEncoder.encode(v, "UTF-8")

    private fun queryValue(url: String, name: String): String? =
        url.substringAfter('?', "").split('&')
            .firstOrNull { it.substringBefore('=').equals(name, ignoreCase = true) }
            ?.substringAfter('=', "")?.let { java.net.URLDecoder.decode(it, "UTF-8") }?.takeIf { it.isNotEmpty() }
}
