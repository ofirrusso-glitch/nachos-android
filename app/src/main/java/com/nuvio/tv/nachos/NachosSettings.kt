package com.nuvio.tv.nachos

import android.content.Context
import com.nuvio.tv.LocaleCache
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.AudioLanguageOption
import com.nuvio.tv.data.local.AutoSkipSegmentType
import com.nuvio.tv.data.local.LayoutPreferenceDataStore
import com.nuvio.tv.data.local.PlayerSettingsDataStore
import com.nuvio.tv.data.local.ThemeDataStore
import com.nuvio.tv.livetv.thumbs.SeekThumbSettings
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/**
 * The settings that follow a profile to every device. This TV's own stores stay what the app reads; here
 * they are read and written under the shared names. Run by [NachosHistorySync].
 */
@Singleton
class NachosSettings @Inject constructor(
    @ApplicationContext private val context: Context,
    private val account: NachosAccountManager,
    private val profiles: ProfileManager,
    private val player: PlayerSettingsDataStore,
    private val theme: ThemeDataStore,
    private val layout: LayoutPreferenceDataStore
) {
    private class State(var user: String, var cursor: Long, val known: MutableMap<String, NachosKnownSetting>, /** Came from elsewhere, waits until nothing plays. */ val waiting: MutableMap<String, String>)

    private val mutex = Mutex()
    private val device = context.getSharedPreferences("nachos_settings", Context.MODE_PRIVATE)
    private val locale = context.getSharedPreferences("app_locale", Context.MODE_PRIVATE)

    val changes: Flow<Unit> = merge(
        player.playerSettings.map { }, theme.amoledMode.map { }, layout.posterCardWidthDp.map { }, NachosPlay.values.map { }, SeekThumbSettings.values.map { }, LocaleCache.changes.map { }
    )

    /** One round: notes what was changed here, takes over what is newer elsewhere, sends the rest. The profile in use only. */
    suspend fun sync(profileId: Int, user: String) = mutex.withLock {
        if (profiles.activeProfileId.value != profileId) return@withLock
        NachosPlay.load(context, profileId)
        SeekThumbSettings.load(context)
        val state = load(profileId, user)
        entered(profileId, state)
        if (profiles.activeProfileId.value != profileId) return@withLock
        // The first time only receives: what the person has chosen elsewhere counts, not what this TV came with.
        if (state.cursor == 0L && !exchange(profileId, state, send = false)) return@withLock
        note(profileId, state)
        exchange(profileId, state, send = true)
    }

    /** Another profile was in use on this TV before: what is kept once for the whole device becomes this one's. */
    private suspend fun entered(profileId: Int, state: State) {
        if (device.getInt("profile", 0) == profileId) return
        for (key in NachosSettingsRules.WHOLE_DEVICE) state.known[key]?.let { take(key, it.value, state, it.at) }
        device.edit().putInt("profile", profileId).apply()
        // Nothing said about it yet: as it is now, and no choice of this profile.
        val now = current()
        for (key in NachosSettingsRules.WHOLE_DEVICE) if (key !in state.known) now[key]?.let { state.known[key] = NachosKnownSetting(it, 0L, it, sent = true) }
        save(profileId, state)
    }

    private suspend fun note(profileId: Int, state: State) {
        if (!NachosPlay.watching && state.waiting.isNotEmpty()) {
            val late = state.waiting.toMap()
            state.waiting.clear()
            late.forEach { (key, value) -> take(key, value, state, state.known[key]?.at ?: 0L) }
        }
        val changed = NachosSettingsRules.changes(current().filterKeys { it !in state.waiting }, state.known, System.currentTimeMillis())
        // What the owner set in the dashboard isn't this person's choice: it isn't sent, and gives way to one.
        val byOwner = account.ownersChoices(profileId)
        for ((key, setting) in changed) {
            val mine = (state.known[key]?.at ?: 0L) > 0L
            state.known[key] = if (!mine && byOwner[key] == setting.value) setting.copy(at = 0L, sent = true) else setting
        }
        save(profileId, state)
    }

    private suspend fun exchange(profileId: Int, state: State, send: Boolean): Boolean {
        var more = true
        while (more) {
            val sending = if (send) state.known.filterValues { !it.sent } else emptyMap()
            val changes = JSONArray(sending.map { (key, s) -> JSONObject().put("key", key).put("value", NachosSettingsRules.value(s.value)).put("at", s.at) })
            val answer = JSONObject(account.settingsSync(profileId, state.cursor, changes.toString()) ?: return false)
            // Another profile came in while the answer was on its way: this TV's stores are that one's now.
            if (profiles.activeProfileId.value != profileId) return false
            sending.forEach { (key, s) -> state.known[key] = s.copy(sent = true) }
            val items = answer.optJSONArray("items") ?: JSONArray()
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                val key = item.optString("key").takeIf { it.isNotEmpty() } ?: continue
                val value = item.opt("value")?.takeIf { it != JSONObject.NULL } ?: continue
                if (NachosSettingsRules.wins(item.optLong("at"), state.known[key])) take(key, NachosSettingsRules.text(value), state, item.optLong("at"))
            }
            state.cursor = maxOf(answer.optLong("cursor", state.cursor), 1L)
            more = answer.optBoolean("more")
            save(profileId, state)
        }
        return true
    }

    private suspend fun take(key: String, value: String, state: State, at: Long) {
        // Another language builds the whole screen again: not in the middle of a film.
        if (key == "app.language" && NachosPlay.watching) {
            state.waiting[key] = value
            state.known[key] = NachosKnownSetting(value, at, null, sent = true)
            return
        }
        // (A setting only another app knows is kept, and nothing is done with it.)
        if (key in NachosSettingsRules.DEFAULTS) runCatching { write(key, NachosSettingsRules.value(value)) }
        state.known[key] = NachosKnownSetting(value, at, current()[key], sent = true)
        // On and the language are one choice in this TV's own store.
        if (key == "subtitles.on" || key == "subtitles.language") for (other in listOf("subtitles.on", "subtitles.language")) state.known[other]?.let { state.known[other] = it.copy(here = current()[other]) }
    }

    /** What this TV does now, under the shared names. */
    suspend fun current(): Map<String, String> {
        val p = player.playerSettings.first()
        val s = p.subtitleStyle
        val play = NachosPlay.values.value
        val on = s.preferredLanguage != "none"
        val tag = locale.getString("locale_tag", null).orEmpty()
        val out = LinkedHashMap<String, Any>()
        when (tag) { "" -> out["app.language"] = "system"; "he", "en" -> out["app.language"] = tag }
        out["look.posterSize"] = NachosSettingsRules.size(layout.posterCardWidthDp.first())
        out["look.black"] = theme.amoledMode.first()
        out["play.autoNext"] = p.streamAutoPlayNextEpisodeEnabled
        out["play.autoSkip"] = AutoSkipSegmentType.INTRO in p.autoSkipSegmentTypes
        out["play.seekStep"] = play.seekStep
        out["play.seekPreviews"] = SeekThumbSettings.values.value.enabled
        out["play.speed"] = play.speed
        out["audio.language"] = when (p.preferredAudioLanguage) { AudioLanguageOption.DEVICE, AudioLanguageOption.DEFAULT -> "system"; else -> p.preferredAudioLanguage }
        out["subtitles.on"] = on
        out["subtitles.language"] = if (on && !s.isPreferredLanguageSystemDefault) s.preferredLanguage else play.subtitleLanguage
        out["subtitles.size"] = s.size
        out["subtitles.color"] = NachosSettingsRules.color(s.textColor)
        out["subtitles.background"] = NachosSettingsRules.coverOf(s.backgroundColor)
        out["subtitles.outline"] = s.outlineEnabled
        out["subtitles.shadow"] = s.shadowEnabled
        out["subtitles.bold"] = s.bold
        return out.mapValues { NachosSettingsRules.text(it.value) }
    }

    /** Sets one setting, from the settings pages or from another device. */
    suspend fun write(key: String, value: Any?) {
        val profile = profiles.activeProfileId.value
        val yes = value as? Boolean
        val number = (value as? Number)?.toDouble()
        val text = value as? String
        when (key) {
            "app.language" -> if (text == "system" || text == "he" || text == "en") account.chooseLanguage(if (text == "system") "" else text)
            "look.posterSize" -> text?.let(NachosSettingsRules::width)?.let { width ->
                // A width between two names that is already called so stays as it was set.
                if (NachosSettingsRules.size(layout.posterCardWidthDp.first()) != text) { layout.setPosterCardWidthDp(width); layout.setPosterCardHeightDp(width * 3 / 2) }
            }
            "look.black" -> yes?.let { theme.setAmoledMode(it) }
            "play.autoNext" -> yes?.let { player.setStreamAutoPlayNextEpisodeEnabled(it) }
            "play.autoSkip" -> yes?.let { player.setAutoSkipSegmentTypeEnabled(AutoSkipSegmentType.INTRO, it); player.setAutoSkipSegmentTypeEnabled(AutoSkipSegmentType.RECAP, it) }
            "play.seekStep" -> number?.toInt()?.takeIf { it in NachosPlay.STEPS }?.let { step -> NachosPlay.update(context, profile) { it.copy(seekStep = step) } }
            "play.seekPreviews" -> yes?.let { on -> SeekThumbSettings.update(context) { it.copy(enabled = on) } }
            "play.speed" -> number?.let { speed -> NachosPlay.update(context, profile) { it.copy(speed = speed.toFloat().coerceIn(0.5f, 2f)) } }
            "audio.language" -> text?.let { player.setPreferredAudioLanguage(if (it == "system") AudioLanguageOption.DEVICE else it) }
            "subtitles.on" -> yes?.let { on ->
                val style = player.playerSettings.first().subtitleStyle
                if (on && style.preferredLanguage == "none") {
                    NachosPlay.load(context, profile)
                    player.setSubtitlePreferredLanguage(NachosPlay.values.value.subtitleLanguage)
                } else if (!on && style.preferredLanguage != "none") {
                    if (!style.isPreferredLanguageSystemDefault) NachosPlay.update(context, profile) { it.copy(subtitleLanguage = style.preferredLanguage) }
                    player.setSubtitlePreferredLanguage("none")
                }
            }
            "subtitles.language" -> text?.takeIf { it.isNotBlank() && it != "none" }?.let { language ->
                NachosPlay.update(context, profile) { it.copy(subtitleLanguage = language) }
                if (player.playerSettings.first().subtitleStyle.preferredLanguage != "none") player.setSubtitlePreferredLanguage(language)
            }
            "subtitles.size" -> number?.let { player.setSubtitleSize(it.toInt()) }
            "subtitles.color" -> text?.let { NachosSettingsRules.color(it) }?.let { player.setSubtitleTextColor(it) }
            "subtitles.background" -> number?.let { player.setSubtitleBackgroundColor(NachosSettingsRules.cover(it.toInt())) }
            "subtitles.outline" -> yes?.let { player.setSubtitleOutlineEnabled(it) }
            "subtitles.shadow" -> yes?.let { player.setSubtitleShadowEnabled(it) }
            "subtitles.bold" -> yes?.let { player.setSubtitleBold(it) }
        }
    }

    private fun file(profileId: Int) = file(context, profileId)

    private fun load(profileId: Int, user: String): State {
        val j = runCatching { JSONObject(file(profileId).readText()) }.getOrNull()?.takeIf { it.optString("user") == user } ?: return State(user, 0L, LinkedHashMap(), LinkedHashMap())
        val known = LinkedHashMap<String, NachosKnownSetting>()
        j.optJSONObject("known")?.let { k -> k.keys().forEach { key -> k.optJSONArray(key)?.let { known[key] = NachosKnownSetting(it.optString(0), it.optLong(1), if (it.isNull(2)) null else it.optString(2), it.optBoolean(3)) } } }
        val waiting = LinkedHashMap<String, String>()
        j.optJSONObject("waiting")?.let { w -> w.keys().forEach { waiting[it] = w.optString(it) } }
        return State(user, j.optLong("cursor"), known, waiting)
    }

    private fun save(profileId: Int, state: State) {
        val known = JSONObject().apply { state.known.forEach { (key, s) -> put(key, JSONArray().put(s.value).put(s.at).put(s.here ?: JSONObject.NULL).put(s.sent)) } }
        val text = JSONObject().put("user", state.user).put("cursor", state.cursor).put("known", known).put("waiting", JSONObject(state.waiting as Map<*, *>)).toString()
        val file = file(profileId)
        val next = File(file.path + ".part")
        next.writeText(text)
        if (!next.renameTo(file)) { file.writeText(text); next.delete() }
    }

    companion object {
        private fun file(context: Context, profileId: Int) = File(context.filesDir, "nachos_settings_$profileId.json")

        /** The settings this person chose for themselves; what the owner sets in the dashboard no longer changes them. */
        fun chosen(context: Context, profileId: Int, user: String?): Set<String> = runCatching {
            val j = JSONObject(file(context, profileId).readText())
            if (user == null || j.optString("user") != user) return emptySet()
            val known = j.getJSONObject("known")
            known.keys().asSequence().filter { (known.optJSONArray(it)?.optLong(1) ?: 0L) > 0L }.toSet()
        }.getOrDefault(emptySet())
    }
}
