package com.nuvio.tv.nachos

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.graphics.createBitmap
import coil3.request.ImageRequest
import coil3.request.transformations
import coil3.size.Size
import coil3.size.pxOrElse
import coil3.transform.Transformation
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.ui.components.PosterCardStyle
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import org.json.JSONArray
import org.json.JSONObject

/** The poster style and today's list this device has. Read in compositions, so a change in the dashboard shows at once. */
object NachosPosters {
    private const val FILE = "nachos_poster_style"
    private const val TODAY_FOR_MS = 48 * 3_600_000L

    var style: NachosPosterStyle by mutableStateOf(NachosPosterStyle())
        private set
    private var today: Map<String, Int> by mutableStateOf(emptyMap())
    @Volatile var todayAskedAt: Long = 0L
        private set

    fun load(context: Context) {
        val prefs = prefs(context)
        style = NachosPosterStyle.parse(prefs.getString("style", null))
        val at = prefs.getLong("today_at", 0L)
        if (System.currentTimeMillis() - at < TODAY_FOR_MS) prefs.getString("today", null)?.let { today = places(it) }
        todayAskedAt = prefs.getLong("today_asked", 0L)
    }

    fun setStyle(context: Context, json: String?) {
        prefs(context).edit().putString("style", json).apply()
        val next = NachosPosterStyle.parse(json)
        if (next != style) style = next
    }

    /** The answer of the backend's "today": { movies: [ids], shows: [ids], at }. */
    fun setToday(context: Context, answer: String) {
        val now = System.currentTimeMillis()
        todayAskedAt = now
        val next = places(answer)
        // (No list right now: the last one stays for as long as it's true enough.)
        if (next.isEmpty()) { prefs(context).edit().putLong("today_asked", now).apply(); return }
        prefs(context).edit().putString("today", answer).putLong("today_at", now).putLong("today_asked", now).apply()
        if (next != today) today = next
    }

    /** The place of a title in today's list; 0 when it isn't there, or its TMDB number isn't known. */
    fun place(type: String, id: String, imdb: String?): Int {
        if (today.isEmpty()) return 0
        val title = NachosIds.title(type, id) ?: imdb?.let { NachosIds.title(type, it) } ?: return 0
        return today[title] ?: 0
    }

    private fun places(text: String): Map<String, Int> = runCatching {
        val j = JSONObject(text)
        val out = HashMap<String, Int>()
        fun add(list: JSONArray?, kind: String) { for (i in 0 until (list?.length() ?: 0)) out.putIfAbsent("$kind:tmdb:${list!!.optInt(i)}", i + 1) }
        add(j.optJSONArray("movies"), "movie"); add(j.optJSONArray("shows"), "series")
        out
    }.getOrDefault(emptyMap())

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
}

/** Cards of the shape the design needs: as high as before, a little narrower when the line is under the poster. */
fun PosterCardStyle.nachosPosterCard(): PosterCardStyle {
    val style = NachosPosters.style
    if (style.mode != NachosPosterStyle.Mode.DESIGN || !style.under || width > height) return this
    return copy(width = height * NachosPosterStyle.UNDER_RATIO)
}

/** What is drawn on one poster. */
data class NachosPosterLook(
    val style: NachosPosterStyle, val words: NachosPosterStyle.Words, val hebrew: Boolean,
    /** A list's title that isn't on the server: darker, and the tab says so. */
    val away: Boolean = false
) {
    val key: String get() = "|np1:${style.look}:$hebrew:$away:${words.tag}:${words.genre}:${words.rating}"

    companion object {
        /** Without the dashboard's design a poster is left alone, but a title that isn't here still says so. */
        fun awayOnly(style: NachosPosterStyle, hebrew: Boolean) =
            NachosPosterLook(style.copy(under = false, color = NachosPosterStyle.Tone.DARK), NachosPosterStyle.Words(away(hebrew), "", ""), hebrew, away = true)

        fun away(hebrew: Boolean) = if (hebrew) "לא בשרת" else "Not on the server"
    }
}

/** The design for [item]'s poster on a card, or null when [address] isn't its poster or the design is off. */
@Composable
fun rememberNachosPoster(item: MetaPreview?, address: String?, numbered: Boolean = false): NachosPosterLook? {
    val style = NachosPosters.style
    if (item == null || address.isNullOrBlank() || address != item.poster || item.posterShape != PosterShape.POSTER) return null
    if (address == com.nuvio.tv.domain.model.PLACEHOLDER_IMAGE_URL) return null
    if (style.mode != NachosPosterStyle.Mode.DESIGN) return if (item.onServer == false) NachosPosterLook.awayOnly(style, nachosAppLanguage() == "he") else null
    val type = item.apiType
    if (type != "movie" && type != "series") return null
    val hebrew = nachosAppLanguage() == "he"
    val place = NachosPosters.place(type, item.id, item.imdbId)
    val facts = NachosFacts.of(titleOf(item), complete = item.genres.isEmpty() || item.released == null)
    return remember(style, item.imdbRating, item.voteCount, item.genres, item.released, place, numbered, hebrew, facts, item.onServer) { nachosPosterLook(item, address, numbered) }
}

private fun titleOf(item: MetaPreview): String? = NachosIds.title(item.apiType, item.id) ?: item.imdbId?.let { NachosIds.title(item.apiType, it) }

/** The same for a picture that is loaded before its card is drawn, so the card finds it ready. */
fun nachosPosterLook(item: MetaPreview?, address: String?, numbered: Boolean): NachosPosterLook? {
    val style = NachosPosters.style
    if (item == null || address.isNullOrBlank() || address != item.poster || item.posterShape != PosterShape.POSTER) return null
    if (address == com.nuvio.tv.domain.model.PLACEHOLDER_IMAGE_URL) return null
    if (style.mode != NachosPosterStyle.Mode.DESIGN) return if (item.onServer == false) NachosPosterLook.awayOnly(style, nachosAppLanguage() == "he") else null
    val type = item.apiType
    if (type != "movie" && type != "series") return null
    val hebrew = nachosAppLanguage() == "he"
    val known = NachosFacts.of(titleOf(item), complete = item.genres.isEmpty() || item.released == null)
    val fact = (known as? NachosFacts.Known.Yes)?.fact
    // The title's own facts first, the same in every row; what this row happens to know fills in.
    val words = style.words(
        score = if (known == NachosFacts.Known.Nobody) item.imdbRating?.toDouble() else fact?.rating,
        votes = fact?.votes ?: item.voteCount,
        genre = fact?.genres?.firstOrNull()?.let { NachosGenres.name(it, hebrew) } ?: NachosGenres.first(item.genres, hebrew),
        released = fact?.released ?: item.released,
        place = NachosPosters.place(type, item.id, item.imdbId), numbered = numbered, hebrew = hebrew, combined = fact != null
    )
    if (item.onServer == false) return NachosPosterLook(style, words.copy(tag = NachosPosterLook.away(hebrew)), hebrew, away = true)
    return NachosPosterLook(style, words, hebrew)
}

/** The design as part of loading the picture: drawn once, off the main thread, and kept in memory with it. */
fun ImageRequest.Builder.nachosPoster(look: NachosPosterLook?): ImageRequest.Builder = if (look == null) this else transformations(NachosPosterDrawing(look))

class NachosPosterDrawing(private val look: NachosPosterLook) : Transformation() {
    override val cacheKey: String = look.key

    override suspend fun transform(input: Bitmap, size: Size): Bitmap {
        val ratio = if (look.style.under) NachosPosterStyle.UNDER_RATIO else 2f / 3f
        val height = size.height.pxOrElse { (input.height * if (look.style.under) 1f + NachosPosterStyle.STRIP else 1f).roundToInt() }.coerceIn(60, 1600)
        // The card's own shape, so nothing is cut off afterwards.
        val width = size.width.pxOrElse { (height * ratio).roundToInt() }.let { if (it.toFloat() / height in ratio * 0.93f..ratio * 1.07f) it else (height * ratio).roundToInt() }
        return draw(input, width, height)
    }

    fun draw(poster: Bitmap, width: Int, height: Int): Bitmap {
        val style = look.style
        val out = createBitmap(width, height)
        val canvas = Canvas(out)
        val picture = if (style.under) height / (1f + NachosPosterStyle.STRIP) else height.toFloat()
        val smooth = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        val (tab, fade) = colors(poster, smooth)
        val area = RectF(0f, 0f, width.toFloat(), picture)

        canvas.drawColor(opaque(fade))
        canvas.drawBitmap(poster, cropped(poster, area.width() / area.height()), area, smooth)
        if (style.under) shade(canvas, fade, picture * 0.96f, picture, width, height.toFloat(), 1f)
        else if (look.words.genre.isNotEmpty() || look.words.rating.isNotEmpty()) shade(canvas, fade, height * 0.76f, height * 0.97f, width, height.toFloat(), style.strength / 100f)

        if (look.away) canvas.drawRect(area, Paint().apply { color = AWAY })

        val text = height * 0.054f
        val middle = if (style.under) (picture + height) / 2f - height * 0.004f else height * 0.895f
        line(canvas, width, middle, text)
        if (look.words.tag.isNotEmpty()) tab(canvas, width, height, tab, text)
        return out
    }

    private fun opaque(rgb: Int) = rgb or (255 shl 24)

    private fun colors(poster: Bitmap, smooth: Paint): Pair<Int, Int> {
        if (look.style.color != NachosPosterStyle.Tone.ART) return look.style.colors(null, 0, 0)
        val small = createBitmap(24, 36)
        // Halved step by step: one long jump would only look at a few of the picture's pixels.
        var from = poster
        while (from.width >= 96 && from.height >= 144) from = Bitmap.createScaledBitmap(from, from.width / 2, from.height / 2, true)
        Canvas(small).drawBitmap(from, cropped(from, 24f / 36f), Rect(0, 0, 24, 36), smooth)
        val pixels = IntArray(24 * 36)
        small.getPixels(pixels, 0, 24, 0, 0, 24, 36)
        return look.style.colors(pixels, 24, 36)
    }

    /** The middle of the picture in the card's shape (posters are nearly always 2:3 already). */
    private fun cropped(b: Bitmap, ratio: Float): Rect {
        val own = b.width.toFloat() / b.height
        return if (own > ratio) { val w = (b.height * ratio).roundToInt(); val x = (b.width - w) / 2; Rect(x, 0, x + w, b.height) }
        else { val h = (b.width / ratio).roundToInt().coerceAtMost(b.height); val y = (b.height - h) / 2; Rect(0, y, b.width, y + h) }
    }

    private fun shade(canvas: Canvas, rgb: Int, from: Float, full: Float, width: Int, to: Float, strength: Float) {
        val clear = rgb and 0xFFFFFF
        fun at(part: Float) = clear or ((255 * part * strength).roundToInt() shl 24)
        val paint = Paint().apply {
            shader = LinearGradient(0f, from, 0f, full, intArrayOf(at(0f), at(0.36f), at(0.82f), at(1f)), floatArrayOf(0f, 0.35f, 0.72f, 1f), Shader.TileMode.CLAMP)
        }
        canvas.drawRect(0f, from, width.toFloat(), to, paint)
    }

    private fun writing(size: Float, bold: Boolean) = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        textSize = size
        typeface = if (bold) BOLD else SEMIBOLD
        color = android.graphics.Color.WHITE
    }

    /** "Drama • ★ 7.1", in Hebrew from the right. */
    private fun line(canvas: Canvas, width: Int, middle: Float, wanted: Float) {
        val (genre, rating) = look.words.genre to look.words.rating
        if (genre.isEmpty() && rating.isEmpty()) return
        fun widthAt(size: Float): Float {
            val p = writing(size, bold = false)
            return (if (genre.isEmpty()) 0f else p.measureText(genre)) + (if (rating.isEmpty()) 0f else size * STAR + size * 0.28f + p.measureText(rating)) +
                (if (genre.isEmpty() || rating.isEmpty()) 0f else size * DOT)
        }
        val room = width * 0.92f
        val size = if (widthAt(wanted) > room) wanted * room / widthAt(wanted) else wanted
        val paint = writing(size, bold = false).apply { alpha = 158 }
        val base = middle - (paint.ascent() + paint.descent()) / 2f
        val rtl = look.hebrew
        var x = if (rtl) (width + widthAt(size)) / 2f else (width - widthAt(size)) / 2f
        fun put(part: Float, draw: (Float) -> Unit) { if (rtl) { x -= part; draw(x) } else { draw(x); x += part } }
        if (genre.isNotEmpty()) put(paint.measureText(genre)) { canvas.drawText(genre, it, base, paint) }
        if (genre.isNotEmpty() && rating.isNotEmpty()) put(size * DOT) { canvas.drawCircle(it + size * DOT / 2f, middle, size * 0.09f, paint) }
        if (rating.isNotEmpty()) {
            put(size * STAR) { canvas.drawPath(star(it + size * STAR / 2f, middle, size * STAR / 2f), paint) }
            put(size * 0.28f) { }
            put(paint.measureText(rating)) { canvas.drawText(rating, it, base, paint) }
        }
    }

    private fun tab(canvas: Canvas, width: Int, height: Int, rgb: Int, size: Float) {
        val paint = writing(size, bold = true)
        val side = height * 0.048f; val high = height * 0.093f; val corner = height * 0.016f
        val wide = (paint.measureText(look.words.tag) + side * 2).coerceAtMost(width.toFloat())
        val left = when {
            look.style.centered -> (width - wide) / 2f
            look.hebrew -> width - wide - height * 0.03f
            else -> height * 0.03f
        }
        val shape = Path().apply { addRoundRect(RectF(left, -corner * 2, left + wide, high), floatArrayOf(0f, 0f, 0f, 0f, corner, corner, corner, corner), Path.Direction.CW) }
        canvas.drawPath(shape, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = if (look.away) AWAY_TAB else opaque(rgb) })
        canvas.drawText(look.words.tag, left + side, high * 0.49f - (paint.ascent() + paint.descent()) / 2f, paint)
    }

    private fun star(x: Float, y: Float, r: Float) = Path().apply {
        for (i in 0 until 10) {
            val a = -Math.PI / 2 + i * Math.PI / 5; val far = if (i % 2 == 0) r else r * 0.46f
            val px = x + (cos(a) * far).toFloat(); val py = y + r * 0.05f + (sin(a) * far).toFloat()
            if (i == 0) moveTo(px, py) else lineTo(px, py)
        }
        close()
    }

    private companion object {
        const val STAR = 0.80f
        const val DOT = 0.72f
        const val AWAY = 0x8C060A14.toInt()
        const val AWAY_TAB = 0xF01B2233.toInt()
        val BOLD: Typeface = Typeface.create("sans-serif", Typeface.BOLD)
        val SEMIBOLD: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
}
