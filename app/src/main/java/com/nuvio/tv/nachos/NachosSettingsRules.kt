package com.nuvio.tv.nachos

import org.json.JSONArray
import org.json.JSONObject

/** What this device knows about one shared setting. [value]: what everybody has; [here]: how this device says it. */
data class NachosKnownSetting(val value: String, val at: Long, val here: String?, val sent: Boolean)

/** The rules of the settings that follow the person (CONTRACT-v30 §6). No Android storage, no network. Values are JSON texts: `true`, `10`, `"he"`. */
object NachosSettingsRules {
    val DEFAULTS: Map<String, String> = linkedMapOf(
        "app.language" to "\"system\"", "look.posterSize" to "\"medium\"", "look.black" to "false",
        "play.autoNext" to "true", "play.autoSkip" to "false", "play.seekStep" to "10", "play.seekPreviews" to "true", "play.speed" to "1",
        "audio.language" to "\"original\"", "subtitles.on" to "true", "subtitles.language" to "\"he\"", "subtitles.size" to "100",
        "subtitles.color" to "\"#ffffff\"", "subtitles.background" to "0", "subtitles.outline" to "true", "subtitles.shadow" to "false", "subtitles.bold" to "false"
    )

    /** Kept once for the whole device, not per profile: another profile's value is not a change by this one. */
    val WHOLE_DEVICE = setOf("app.language", "play.seekPreviews")

    fun text(value: Any): String = when (value) {
        is Float -> number(value.toDouble())
        is Double -> number(value)
        else -> JSONArray().put(value).toString().let { it.substring(1, it.length - 1) }
    }

    private fun number(v: Double): String = if (v == Math.rint(v)) v.toLong().toString() else (Math.round(v * 100) / 100.0).toString()

    fun value(text: String): Any? = runCatching { JSONArray("[$text]").get(0).takeIf { it != JSONObject.NULL } }.getOrNull()

    /**
     * What the person changed on this device since the last look. A setting that was never touched here
     * and isn't known from elsewhere says nothing, so a new device never spreads its defaults.
     */
    fun changes(current: Map<String, String>, known: Map<String, NachosKnownSetting>, now: Long): Map<String, NachosKnownSetting> {
        val out = LinkedHashMap<String, NachosKnownSetting>()
        for ((key, here) in current) {
            val before = known[key]
            when {
                before == null -> if (here != DEFAULTS[key]) out[key] = NachosKnownSetting(here, now, here, sent = false)
                before.here != null && before.here != here -> out[key] = NachosKnownSetting(here, maxOf(now, before.at + 1), here, sent = false)
            }
        }
        return out
    }

    /** Whether what came from another device is taken over. */
    fun wins(at: Long, mine: NachosKnownSetting?): Boolean = mine == null || at > mine.at

    fun size(widthDp: Int): String = when { widthDp < 116 -> "small"; widthDp <= 130 -> "medium"; else -> "large" }
    fun width(size: String): Int? = when (size) { "small" -> 104; "medium" -> 126; "large" -> 140; else -> null }

    fun color(argb: Int): String = "#%06x".format(argb and 0xFFFFFF)
    fun color(text: String): Int? = text.takeIf { Regex("^#[0-9a-fA-F]{6}$").matches(it) }?.drop(1)?.toInt(16)?.or(0xFF shl 24)
    /** How dark a colour is behind the text, in percent, and back. */
    fun coverOf(argb: Int): Int = Math.round((argb ushr 24) * 100 / 255f)
    fun cover(percent: Int): Int = Math.round(percent.coerceIn(0, 100) * 255 / 100f) shl 24
}
