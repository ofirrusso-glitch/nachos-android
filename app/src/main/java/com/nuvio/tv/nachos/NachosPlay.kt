package com.nuvio.tv.nachos

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** The profile's own way of playing that the player keeps nowhere else: how far a press jumps, and the usual speed. */
object NachosPlay {
    data class Values(val seekStep: Int = 10, val speed: Float = 1f, /** The subtitle language to go back to when subtitles are turned on again. */ val subtitleLanguage: String = "he")

    val STEPS = listOf(5, 10, 15, 30)
    val SPEEDS = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)

    private val mutable = MutableStateFlow(Values())
    val values: StateFlow<Values> = mutable
    private var profile = -1

    /** A film, an episode or Live TV fills the screen now: nothing that rebuilds the screen may happen. */
    @Volatile var watching = false

    val stepMs: Long get() = mutable.value.seekStep * 1_000L

    @Synchronized
    fun load(context: Context, profileId: Int) {
        if (profile == profileId) return
        val p = prefs(context, profileId)
        profile = profileId
        mutable.value = Values(p.getInt("step", 10).takeIf { it in STEPS } ?: 10, p.getFloat("speed", 1f).coerceIn(0.5f, 2f), p.getString("subtitles", null) ?: "he")
    }

    @Synchronized
    fun update(context: Context, profileId: Int, change: (Values) -> Values) {
        load(context, profileId)
        val next = change(mutable.value)
        prefs(context, profileId).edit().putInt("step", next.seekStep).putFloat("speed", next.speed).putString("subtitles", next.subtitleLanguage).apply()
        mutable.value = next
    }

    private fun prefs(context: Context, profileId: Int) = context.applicationContext.getSharedPreferences("nachos_play_$profileId", Context.MODE_PRIVATE)
}
