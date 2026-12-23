package com.nuvio.tv.nachos

import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import org.json.JSONObject

/**
 * The one design every poster gets (dashboard → Posters): what is written on it and in which colours.
 * The poster itself, with its own title, is never changed. Rules shared with the other apps
 * (CONTRACT-v29, section 3); no drawing here, see [NachosPosterDrawing].
 */
data class NachosPosterStyle(
    val mode: Mode = Mode.DESIGN,
    /** The whole poster with the line on a strip under it, or the line on the poster's own lowest part. */
    val under: Boolean = true,
    val rating: Boolean = true,
    val genre: Boolean = true,
    val tags: List<Tag> = listOf(Tag.Today(100), Tag.New(30), Tag.Top(8.3)),
    val centered: Boolean = true,
    val color: Tone = Tone.ART,
    val accent: Int = 0x527f8d,
    val strength: Int = 100
) {
    enum class Mode { DESIGN, PLAIN, SERVICE }
    enum class Tone { ART, DARK, ACCENT }
    sealed interface Tag {
        data class Today(val max: Int) : Tag
        data class New(val days: Int) : Tag
        data class Top(val min: Double) : Tag
    }

    /** The parts that change how a poster looks, for the name of its picture in memory. */
    val look: String get() = "$under,$centered,$color,$accent,$strength"

    data class Words(val tag: String, val genre: String, val rating: String)

    /** [place]: in today's list, 0 when it isn't there. [votes]: TMDB's, null when nobody said how many
     *  there are. [combined]: [score] is the average of several platforms, which left out the ones with hardly any votes. */
    fun words(score: Double?, votes: Int?, genre: String, released: String?, place: Int, numbered: Boolean, hebrew: Boolean, today: LocalDate = LocalDate.now(), combined: Boolean = false): Words {
        val day = released?.take(10)?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        val tag = tags.firstNotNullOfOrNull { t ->
            when (t) {
                is Tag.Today -> if (!numbered && place in 1..t.max) (if (hebrew) "\u2066#$place\u2069 היום" else "#$place Today") else null
                is Tag.New -> if (day != null && !day.isAfter(today) && ChronoUnit.DAYS.between(day, today) <= t.days) (if (hebrew) "חדש" else "New") else null
                is Tag.Top -> if (score != null && score >= t.min && (votes ?: 0) >= 1000) (if (hebrew) "מדורג גבוה" else "Top rated") else null
            }
        }.orEmpty()
        val enough = score != null && score > 0 && (combined || votes == null || votes >= 10)
        return Words(tag, if (this.genre) genre else "", if (rating && enough) String.format(Locale.US, "%.1f", score) else "")
    }

    /** The tab's and the fade's colour (RGB) from the pixels of a small copy of the poster, row by row. */
    fun colors(pixels: IntArray?, width: Int, height: Int): Pair<Int, Int> = when {
        color == Tone.ACCENT -> limited(accent, 0.14, 0.42) to DARK_FADE
        color == Tone.DARK || pixels == null -> DARK_TAB to DARK_FADE
        else -> limited(average(pixels, width, 0, max(1, (height * 0.25).roundToInt())), 0.14, 0.42) to
            limited(average(pixels, width, height - max(1, (height * 0.1).roundToInt()), height), 0.05, 0.13)
    }

    companion object {
        /** Card and poster, as width : height, when the line is under the poster. */
        const val UNDER_RATIO = 2f / 3.345f
        const val STRIP = 0.115f
        private const val DARK_TAB = 0x1c1b29
        private const val DARK_FADE = 0x0b0d16

        fun parse(text: String?): NachosPosterStyle {
            val j = text?.takeIf { it.isNotBlank() && it != "null" }?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return NachosPosterStyle()
            val d = NachosPosterStyle()
            val tags = j.optJSONArray("tags")?.let { list ->
                (0 until list.length()).mapNotNull { i ->
                    val t = list.optJSONObject(i) ?: return@mapNotNull null
                    fun number(name: String, low: Double, high: Double, other: Double) = t.optDouble(name).let { if (it.isNaN()) other else it.coerceIn(low, high) }
                    when (t.optString("type")) {
                        "today" -> Tag.Today(number("max", 1.0, 100.0, 100.0).roundToInt())
                        "new" -> Tag.New(number("days", 1.0, 365.0, 30.0).roundToInt())
                        "top" -> Tag.Top(number("min", 1.0, 10.0, 8.3))
                        else -> null
                    }
                }.distinctBy { it::class }
            } ?: d.tags
            return NachosPosterStyle(
                mode = when (j.optString("mode")) { "plain" -> Mode.PLAIN; "service" -> Mode.SERVICE; else -> Mode.DESIGN },
                under = j.optString("place") != "over", rating = j.optBoolean("rating", true), genre = j.optBoolean("genre", true), tags = tags,
                centered = j.optString("tagPlace") != "start",
                color = when (j.optString("color")) { "dark" -> Tone.DARK; "accent" -> Tone.ACCENT; else -> Tone.ART },
                accent = j.optString("accent").takeIf { Regex("^#[0-9a-fA-F]{6}$").matches(it) }?.drop(1)?.toInt(16) ?: d.accent,
                strength = j.optInt("strength", 100).coerceIn(40, 100)
            )
        }

        private fun average(pixels: IntArray, width: Int, from: Int, to: Int): Int {
            var r = 0.0; var g = 0.0; var b = 0.0; var all = 0.0
            for (i in from * width until to * width) {
                val p = pixels[i]
                val weight = 0.15 + hsl(p)[1]
                r += (p shr 16 and 255) * weight; g += (p shr 8 and 255) * weight; b += (p and 255) * weight; all += weight
            }
            return rgb(r / all, g / all, b / all)
        }

        private fun rgb(r: Double, g: Double, b: Double) = (r.roundToInt().coerceIn(0, 255) shl 16) or (g.roundToInt().coerceIn(0, 255) shl 8) or b.roundToInt().coerceIn(0, 255)

        private fun hsl(p: Int): DoubleArray {
            val r = (p shr 16 and 255) / 255.0; val g = (p shr 8 and 255) / 255.0; val b = (p and 255) / 255.0
            val top = max(r, max(g, b)); val low = min(r, min(g, b)); val l = (top + low) / 2; val d = top - low
            if (d == 0.0) return doubleArrayOf(0.0, 0.0, l)
            val h = when (top) { r -> ((g - b) / d + 6) % 6; g -> (b - r) / d + 2; else -> (r - g) / d + 4 } * 60
            return doubleArrayOf(h, d / (1 - abs(2 * l - 1)), l)
        }

        private fun limited(p: Int, low: Double, high: Double): Int {
            val (h, s, was) = hsl(p)
            val l = was.coerceIn(low, high)
            fun channel(n: Int): Double { val k = (n + h / 30) % 12; return 255 * (l - s * min(l, 1 - l) * max(-1.0, min(k - 3, min(9 - k, 1.0)))) }
            return rgb(channel(0), channel(8), channel(4))
        }
    }
}
