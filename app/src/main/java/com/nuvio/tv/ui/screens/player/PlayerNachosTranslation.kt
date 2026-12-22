package com.nuvio.tv.ui.screens.player

import android.util.Log
import androidx.annotation.StringRes
import androidx.media3.common.C
import com.nuvio.tv.R
import com.nuvio.tv.domain.model.Subtitle
import com.nuvio.tv.nachos.NachosSubtitleRules
import com.nuvio.tv.nachos.NachosSubtitles
import com.nuvio.tv.nachos.NachosSubtitlesEntryPoint
import com.nuvio.tv.ui.screens.player.autosync.EmbeddedSubtitleTimelineLoader
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Nachos: the Hebrew subtitles of the video being played, in this order and without a word on the
 * screen: a full Hebrew subtitle inside the video, then one the backend found that belongs to this
 * very file, then a translation made from one that belongs to it. Only while a translation is really
 * being made does a small line say so; where things stand can be read in the subtitle settings.
 */
internal class NachosSubtitleSession {
    var fetchJob: Job? = null
    var translationJob: Job? = null
    /** The providers were asked for this video (not when it has its own Hebrew subtitle). */
    var searched = false
    var watchJob: Job? = null
    var useJob: Job? = null
    val chosen = NachosSubtitleRules.Chosen()
    /** The subtitles already shown for this video, so "try another" goes down the list. */
    val tried = mutableSetOf<String>()
    val fixTries = mutableMapOf<String, Int>()
}

/** Shown in the subtitle settings only. */
enum class NachosSubtitleStatus(@StringRes val text: Int) {
    CHECKING(R.string.nachos_subs_checking),
    TRANSLATING(R.string.nachos_translating),
    UNCONFIRMED(R.string.nachos_subs_unconfirmed),
    NONE(R.string.nachos_subs_none),
    QUOTA(R.string.nachos_translation_quota),
    TRANSLATION_OFF(R.string.nachos_translation_not_configured),
    LAST_ONE(R.string.nachos_subtitle_next_again),
    NO_OTHER(R.string.nachos_subtitle_next_none)
}

private fun PlayerRuntimeController.nachosSubtitles(): NachosSubtitles? = runCatching {
    EntryPointAccessors.fromApplication(context.applicationContext, NachosSubtitlesEntryPoint::class.java).nachosSubtitles()
}.getOrNull()

private fun PlayerRuntimeController.wantsHebrewFirst(): Boolean =
    subtitleLanguageTargets().firstOrNull()?.let { PlayerSubtitleUtils.matchesLanguageCode(it, "he") } == true

/** May this one be shown without the person choosing it? */
internal fun nachosMayAutoSelect(subtitle: Subtitle): Boolean =
    NachosSubtitleRules.mayShowUnasked(subtitle, hebrew = PlayerSubtitleUtils.matchesLanguageCode(subtitle.lang, "he"))

/** A new video (or episode): what was known about the last one is let go, after keeping its choice. */
internal fun PlayerRuntimeController.nachosSubtitlesForNewVideo() {
    nachosKeepLastSubtitle()
    val session = nachosSubtitleSession
    session.fetchJob?.cancel()
    session.translationJob?.cancel()
    session.searched = false
    nachosReportUseLater()
    session.tried.clear()
    session.fixTries.clear()
    _uiState.update { it.copy(nachosTranslationProgress = null, nachosSubtitleStatus = null) }
}

/**
 * Waits (in the background, playback never does) until the video's own tracks are known, and says
 * what can be told about the file: its length, its languages, and when the lines of one of its own
 * subtitles begin.
 */
internal suspend fun PlayerRuntimeController.nachosWaitForVideoTracks(): NachosSubtitles.Evidence {
    var waited = 0L
    while (waited < NACHOS_TRACKS_WAIT_MS && (!hasScannedTextTracksOnce || currentPlaybackDurationMs() <= 0)) {
        delay(NACHOS_TRACKS_STEP_MS)
        waited += NACHOS_TRACKS_STEP_MS
    }
    if (nachosUsesOwnHebrew()) return NachosSubtitles.Evidence()
    val state = _uiState.value
    val timeline = try {
        EmbeddedSubtitleTimelineLoader.load(currentStreamUrl, currentHeaders)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }
    // The fullest track of the video: not signs only, not a commentary.
    val reference = timeline?.tracks.orEmpty()
        .filter { it.selectionFlags and C.SELECTION_FLAG_FORCED == 0 && it.roleFlags and C.ROLE_FLAG_COMMENTARY == 0 }
        .filter { it.cues.size >= NACHOS_REFERENCE_MIN_LINES }
        .maxByOrNull { it.cues.size }
    return NachosSubtitles.Evidence(
        durationMs = currentPlaybackDurationMs().takeIf { it > 0 },
        audioLanguage = selectedAudioTrackForSubtitleMatching(state)?.language?.let { PlayerSubtitleUtils.normalizeLanguageCode(it) },
        embedded = (state.subtitleTracks + state.serverSubtitleTracks).filterNot { it.isForced }
            .mapNotNull { it.language?.takeIf { l -> l.isNotBlank() }?.let(PlayerSubtitleUtils::normalizeLanguageCode) }
            .distinct().take(40),
        referenceLanguage = reference?.language?.takeIf { it.isNotBlank() }?.let { PlayerSubtitleUtils.normalizeLanguageCode(it) },
        referenceStarts = reference?.cues.orEmpty().map { it.startTimeMs }.filter { it >= 0 }.distinct().sorted()
    )
}

/** Hebrew is wanted, and the video brings a full Hebrew subtitle itself: nothing to look for. */
internal fun PlayerRuntimeController.nachosUsesOwnHebrew(): Boolean {
    if (!wantsHebrewFirst()) return false
    // The person's own earlier choice of another subtitle for this series still has to be found.
    if (persistedTrackPreference?.subtitle is PlayerRuntimeController.RememberedSubtitleSelection.Addon) return false
    return nachosHasOwnHebrew()
}

/**
 * By language or by name ("Hebrew", "עברית"), since files often leave the language empty. A
 * forced track (only signs and foreign lines) doesn't count.
 */
private fun PlayerRuntimeController.nachosHasOwnHebrew(): Boolean {
    fun hebrewName(text: String?) = text != null && (HEBREW_NAME.containsMatchIn(text) || text.contains("עברית"))
    fun forcedName(text: String?) = text != null && FORCED_NAME.containsMatchIn(text)
    val state = _uiState.value
    return (state.subtitleTracks + state.serverSubtitleTracks).any {
        !it.isForced && !forcedName(it.name) && (PlayerSubtitleUtils.matchesLanguageCode(it.language, "he") || hebrewName(it.name))
    } || streamSubtitles.any { PlayerSubtitleUtils.matchesLanguageCode(it.lang, "he") || hebrewName(it.label) }
}

private val HEBREW_NAME = Regex("(?i)\\b(heb|hebrew|iw)\\b")
private val FORCED_NAME = Regex("(?i)\\b(forced|signs)\\b")

/** The person opened the subtitle settings: now the whole list is wanted, also when it wasn't needed. */
internal fun PlayerRuntimeController.nachosLoadFullSubtitleList() {
    if (nachosSubtitleSession.searched || nachosSubtitleSession.fetchJob?.isActive == true) return
    if (buildSubtitleFetchRequest() == null) return
    fetchAddonSubtitles(auto = false)
}

/** After the search: nothing Hebrew belongs to this file, so one is translated from one that does. */
internal fun PlayerRuntimeController.maybeTranslateSubtitlesToHebrew(evidence: NachosSubtitles.Evidence) {
    if (!wantsHebrewFirst()) return
    if (nachosHasOwnHebrew() || nachosHasFittingHebrew()) return
    if (nachosSpeaksHebrew()) return
    val nachos = nachosSubtitles() ?: return
    // The backend knows better: the owner turned this title's translation off, say.
    if (nachos.translationWanted == false) return
    val session = nachosSubtitleSession
    if (session.translationJob?.isActive == true) return
    val displayTitle = _uiState.value.contentName ?: title
    val lastResort = nachos.lastResortId
    session.translationJob = scope.launch {
        val translated = try {
            nachos.translateToHebrew(displayTitle, evidence, own = nachosOwnText()) { done, total ->
                // Only now is a translation really being made: the one time a line shows on the picture.
                val part = if (total > 0) done.toFloat() / total else 0f
                _uiState.update { it.copy(nachosTranslationProgress = part, nachosSubtitleStatus = NachosSubtitleStatus.TRANSLATING) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(PlayerRuntimeController.TAG, "Hebrew translation failed: ${e.javaClass.simpleName}")
            null
        }
        _uiState.update { it.copy(nachosTranslationProgress = null, nachosSubtitleStatus = null) }
        if (nachosHasOwnHebrew() || nachosHasFittingHebrew()) return@launch
        if (translated != null) {
            if (_uiState.value.addonSubtitles.none { it.id == translated.id }) {
                _uiState.update { it.copy(addonSubtitles = listOf(translated) + it.addonSubtitles) }
            }
            nachosShow(translated)
            return@launch
        }
        // Nothing that belongs to this file. The last resort is a Hebrew one that nothing speaks
        // against; the player still tries to time it. It is never translated from or remembered.
        Log.i(PlayerRuntimeController.TAG, "Hebrew translation: none (${nachos.lastError})")
        val hebrew = _uiState.value.addonSubtitles.filter { PlayerSubtitleUtils.matchesLanguageCode(it.lang, "he") }
        val fallback = hebrew.firstOrNull { it.id == lastResort }
            ?: hebrew.firstOrNull { it.suitable == null && !it.id.startsWith(NachosSubtitles.ID_PREFIX) }
        val why = when (nachos.lastError) {
            "translation_not_configured", "translation_key_invalid", "translation_model_unavailable" -> NachosSubtitleStatus.TRANSLATION_OFF
            "translation_quota" -> NachosSubtitleStatus.QUOTA
            else -> NachosSubtitleStatus.NONE
        }
        _uiState.update { it.copy(nachosSubtitleStatus = if (fallback != null) NachosSubtitleStatus.UNCONFIRMED else why) }
        if (fallback != null) nachosShow(fallback)
    }
}

/** A subtitle that came with the video itself, to translate from: Arabic first, then English. */
private suspend fun PlayerRuntimeController.nachosOwnText(): Pair<String, String>? {
    val own = listOf("ar", "en").firstNotNullOfOrNull { language ->
        streamSubtitles.firstOrNull { PlayerSubtitleUtils.matchesLanguageCode(it.lang, language) && !addonSubtitleIsForced(it) }?.let { it to language }
    } ?: return null
    val text = try {
        downloadSubtitleBody(own.first.url, own.first.lang, own.first.headers)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }
    return text?.takeIf { it.isNotBlank() }?.let { it to own.second }
}

/**
 * Puts it on the screen, unless the person chose something themselves. Chosen directly: the general
 * automatic choice gives up when the player happens to be buffering at that moment, and nothing
 * asks it again, so a finished translation could stay hidden in the list.
 */
private fun PlayerRuntimeController.nachosShow(subtitle: Subtitle) {
    if (isUserExplicitSubtitleSelection || subtitleDisabledByPersistedPreference || hasBurnedInServerSubtitle) return
    if (nachosSpeaksHebrew()) return
    if (_uiState.value.selectedAddonSubtitle?.id == subtitle.id) return
    autoSubtitleSelected = true
    selectAddonSubtitle(subtitle)
    runSelectedAutomaticSubtitleSync(subtitle) // AutoSync hook
}

private fun PlayerRuntimeController.nachosSpeaksHebrew(): Boolean {
    val audio = selectedAudioTrackForSubtitleMatching(_uiState.value)?.language ?: return false
    return PlayerSubtitleUtils.matchesLanguageCode(audio, "he")
}

private fun PlayerRuntimeController.nachosHasFittingHebrew(): Boolean =
    _uiState.value.addonSubtitles.any { PlayerSubtitleUtils.matchesLanguageCode(it.lang, "he") && nachosMayAutoSelect(it) }

/**
 * Nachos "out of sync?": the first press syncs the chosen subtitle again by the audio (speech
 * timing) and remembers that for everyone; the next press goes to the next subtitle.
 */
internal fun PlayerRuntimeController.nachosFixSubtitle() {
    val current = _uiState.value.selectedAddonSubtitle
    if (current != null) {
        val fixTries = nachosSubtitleSession.fixTries
        val tries = fixTries[current.url] ?: 0
        fixTries[current.url] = tries + 1
        if (tries == 0) {
            // Remembered for everyone: this subtitle goes last for this file from now on.
            val filename = currentFilename
            nachosSubtitles()?.let { nachos -> scope.launch { runCatching { nachos.reportOutOfSync(current, filename) } } }
            applySubtitleSyncAction(SubtitleSyncAction.FORCE_AUDIO)
            return
        }
    }
    nachosTryAnotherSubtitle()
}

/**
 * Nachos "try another subtitle": the next best one of the same language (the list comes in order for
 * this file). After the last one it starts again from the best. None of those passed on the way is
 * remembered; only the last one, when it was really watched (see [nachosKeepLastSubtitle]).
 */
internal fun PlayerRuntimeController.nachosTryAnotherSubtitle() {
    val state = _uiState.value
    val current = state.selectedAddonSubtitle
    val tried = nachosSubtitleSession.tried
    current?.let { tried += it.id }
    val language = PlayerSubtitleUtils.normalizeLanguageCode(
        current?.lang ?: state.subtitleTracks.firstOrNull { it.isSelected }?.language ?: "he"
    )
    val sameLanguage = state.addonSubtitles.filter { PlayerSubtitleUtils.matchesLanguageCode(it.lang, language) }
    var status: NachosSubtitleStatus? = null
    val next = NachosSubtitleRules.next(sameLanguage, current?.id, tried) ?: run {
        tried.clear()
        status = NachosSubtitleStatus.LAST_ONE
        NachosSubtitleRules.next(sameLanguage, current?.id, emptySet())
    }
    if (next == null) {
        _uiState.update { it.copy(nachosSubtitleStatus = NachosSubtitleStatus.NO_OTHER) }
        return
    }
    _uiState.update { it.copy(nachosSubtitleStatus = status) }
    onEvent(PlayerEvent.OnSelectAddonSubtitle(next))
}

/** Called for every choice the person makes themselves; null for none, or one inside the video. */
internal fun PlayerRuntimeController.nachosChoiceMade(subtitle: Subtitle?) {
    val session = nachosSubtitleSession
    session.watchJob?.cancel()
    session.chosen.choose(
        subtitle?.takeIf { it.id.startsWith(NachosSubtitles.ID_PREFIX) }
            ?.let { NachosSubtitleRules.Chosen.Pick(it, currentFilename, nachosSubtitles()?.currentLookup) }
    )
    if (subtitle == null) return
    session.watchJob = scope.launch {
        // Actual watching with it, not a paused picture.
        while (true) {
            delay(NACHOS_WATCH_STEP_MS)
            val state = _uiState.value
            if (state.isPlaying) session.chosen.watched(NACHOS_WATCH_STEP_MS, state.selectedAddonSubtitle?.id)
        }
    }
}

/**
 * The end of the video, or of the player: the last subtitle the person chose and went on watching
 * with is remembered for this file. Nothing else is.
 */
internal fun PlayerRuntimeController.nachosKeepLastSubtitle() {
    val session = nachosSubtitleSession
    session.watchJob?.cancel()
    val pick = session.chosen.keep() ?: return
    val nachos = nachosSubtitles() ?: return
    // The player's own scope is closing.
    nachosKeepScope.launch { runCatching { nachos.savePick(pick.subtitle, pick.filename, pick.lookup) } }
}

/**
 * After two minutes of really watching, once for each video: which subtitle is on (or none), so the
 * dashboard can say what people use. Only the kind, the language and the backend's own id are sent.
 */
private fun PlayerRuntimeController.nachosReportUseLater() {
    val session = nachosSubtitleSession
    session.useJob?.cancel()
    session.useJob = scope.launch {
        var watched = 0L
        while (watched < NACHOS_USED_AFTER_MS) {
            delay(NACHOS_WATCH_STEP_MS)
            if (_uiState.value.isPlaying) watched += NACHOS_WATCH_STEP_MS
        }
        // Still being translated: what is on now isn't what will be watched.
        while (session.translationJob?.isActive == true) delay(NACHOS_WATCH_STEP_MS)
        val nachos = nachosSubtitles() ?: return@launch
        val lookup = nachosUseLookup(nachos) ?: return@launch
        val used = nachosUsedNow()
        runCatching { nachos.reportUse(used, currentFilename, lookup) }
            .onFailure { if (it is CancellationException) throw it }
    }
}

/** The title being played; one with its own Hebrew subtitle was never searched for. */
private fun PlayerRuntimeController.nachosUseLookup(nachos: NachosSubtitles): NachosSubtitles.Lookup? {
    val request = buildSubtitleFetchRequest() ?: return nachos.currentLookup
    return NachosSubtitles.Lookup.from(request.id, request.videoId, currentFilename) ?: nachos.currentLookup
}

private fun PlayerRuntimeController.nachosUsedNow(): NachosSubtitles.Used {
    val state = _uiState.value
    fun code(language: String?) = language?.takeIf { it.isNotBlank() }?.let(PlayerSubtitleUtils::normalizeLanguageCode).orEmpty()
    state.selectedAddonSubtitle?.let { s ->
        val ours = s.id.startsWith(NachosSubtitles.ID_PREFIX)
        return NachosSubtitles.Used(
            kind = when {
                NachosSubtitles.isTranslation(s) -> "ai"
                s.isStreamProvided -> "embedded" // the media server's own, beside the video
                else -> "external"
            },
            lang = code(s.lang),
            id = if (ours) s.id.removePrefix(NachosSubtitles.ID_PREFIX) else "",
            provider = if (ours) NachosSubtitleRules.providerOf(s.id) else s.addonName,
            release = if (ours) s.label.orEmpty() else ""
        )
    }
    val inside = (state.subtitleTracks + state.serverSubtitleTracks).firstOrNull { it.isSelected }
    return if (inside != null) NachosSubtitles.Used("embedded", code(inside.language)) else NachosSubtitles.Used("off", "")
}

private val nachosKeepScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

private const val NACHOS_TRACKS_WAIT_MS = 12_000L
private const val NACHOS_TRACKS_STEP_MS = 250L
private const val NACHOS_REFERENCE_MIN_LINES = 40
private const val NACHOS_USED_AFTER_MS = 120_000L
private const val NACHOS_WATCH_STEP_MS = 5_000L
