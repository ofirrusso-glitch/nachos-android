package com.nuvio.tv.nachos

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.size.Size
import coil3.toBitmap
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The colours of a title's own artwork: [deep] is dark enough for white text to stand on, [accent]
 * is the artwork's liveliest colour. Until the artwork is read (or when it has no colour) both are
 * the app's usual dark blue-grey.
 */
data class NachosArtColors(val deep: Color, val accent: Color) {
    companion object {
        val PLAIN = NachosArtColors(Color(0xFF0B0E16), Color(0xFF7FA6D9))
        private val known = ConcurrentHashMap<String, NachosArtColors>()

        fun known(address: String?): NachosArtColors = address?.let { known[it] } ?: PLAIN

        internal suspend fun read(context: Context, address: String): NachosArtColors? = known[address] ?: withContext(Dispatchers.Default) {
            runCatching {
                val request = ImageRequest.Builder(context).data(address).size(Size(96, 96)).allowHardware(false).build()
                val image = (SingletonImageLoader.get(context).execute(request) as? SuccessResult)?.image ?: return@runCatching null
                of(image.toBitmap())
            }.getOrNull()
        }?.also { known[address] = it }

        private fun of(bitmap: Bitmap): NachosArtColors? {
            val step = max(1, max(bitmap.width, bitmap.height) / 48)
            val pixels = ArrayList<Int>()
            for (y in 0 until bitmap.height step step) for (x in 0 until bitmap.width step step) pixels += bitmap.getPixel(x, y)
            val (deep, accent) = pick(pixels) ?: return null
            return NachosArtColors(Color(deep), Color(accent))
        }

        /**
         * The strongest hue of the picture, as (deep, accent) in ARGB. Hues are counted by how colourful
         * their pixels are, so a small bright shape wins over a large grey wall. Null: a grey picture.
         */
        fun pick(pixels: List<Int>): Pair<Int, Int>? {
            val weight = FloatArray(BUCKETS)
            val bright = FloatArray(BUCKETS)
            for (p in pixels) {
                if ((p ushr 24) < 128) continue
                val r = (p shr 16 and 255) / 255f; val g = (p shr 8 and 255) / 255f; val b = (p and 255) / 255f
                val high = max(r, max(g, b)); val low = min(r, min(g, b))
                val chroma = high - low
                if (high < 0.12f || chroma < 0.10f) continue
                val i = (hue(r, g, b, high, chroma) / 360f * BUCKETS).toInt().coerceIn(0, BUCKETS - 1)
                weight[i] += chroma * chroma
                bright[i] += high * chroma * chroma
            }
            // A hue next to a strong one belongs with it.
            val best = (0 until BUCKETS).maxByOrNull { weight[it] + 0.5f * (weight[(it + 1) % BUCKETS] + weight[(it + BUCKETS - 1) % BUCKETS]) } ?: return null
            if (weight[best] <= 0.004f * pixels.size) return null
            val h = (best + 0.5f) * 360f / BUCKETS
            return argb(h, 0.62f, 0.20f) to argb(h, 0.62f, (bright[best] / weight[best]).coerceIn(0.78f, 0.96f))
        }

        private const val BUCKETS = 24

        private fun hue(r: Float, g: Float, b: Float, high: Float, chroma: Float): Float {
            val h = when (high) {
                r -> ((g - b) / chroma) % 6f
                g -> (b - r) / chroma + 2f
                else -> (r - g) / chroma + 4f
            } * 60f
            return if (h < 0) h + 360f else h
        }

        private fun argb(h: Float, s: Float, v: Float): Int {
            fun channel(n: Float): Int {
                val k = (n + h / 60f) % 6f
                return ((v - v * s * max(0f, min(k, min(4f - k, 1f)))) * 255f + 0.5f).toInt()
            }
            return (255 shl 24) or (channel(5f) shl 16) or (channel(3f) shl 8) or channel(1f)
        }
    }
}

/** The colours of [address], read once; the last ones stay until the new ones are known. */
@Composable
fun rememberNachosArtColors(address: String?): NachosArtColors {
    val context = LocalContext.current
    var colors by remember { mutableStateOf(NachosArtColors.known(address)) }
    LaunchedEffect(address) {
        colors = if (address.isNullOrBlank()) NachosArtColors.PLAIN else NachosArtColors.read(context, address) ?: NachosArtColors.PLAIN
    }
    return colors
}
