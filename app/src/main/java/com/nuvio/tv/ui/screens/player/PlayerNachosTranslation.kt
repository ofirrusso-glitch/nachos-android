package com.nuvio.tv.ui.screens.player

import android.util.Log
import com.nuvio.tv.domain.model.Subtitle
import com.nuvio.tv.nachos.NachosSubtitles
import com.nuvio.tv.nachos.NachosSubtitlesEntryPoint
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Nachos: the last step of the Hebrew subtitle chain. When the person wants Hebrew and nothing
 * Hebrew was found (no built-in or add-on subtitle, and none inside the video), the best English
 * subtitle is translated into Hebrew with AI on the backend. It is added to the list and chosen
 * automatically unless the person already picked a subtitle themselves; the player's automatic
 * sync then times it to the video like any other subtitle.
 */
private var nachosTranslationJob: Job? = null
private var nachosTranslationKey: String? = null

internal fun PlayerRuntimeController.maybeTranslateSubtitlesToHebrew(available: List<Subtitle>) {
    // Hebrew unless the person chose another language (or no subtitles) as their first choice.
    val first = subtitleLanguageTargets().firstOrNull()
    val wantsHebrew = first == null || PlayerSubtitleUtils.matchesLanguageCode(first, "he")
    if (!wantsHebrew) return
    val state = _uiState.value
    val hasHebrew = available.any { PlayerSubtitleUtils.matchesLanguageCode(it.lang, "he") } ||
        state.subtitleTracks.any { PlayerSubtitleUtils.matchesLanguageCode(it.language, "he") }
    if (hasHebrew) return
    // The source: the best built-in English subtitle (ranked for this file), then any English
    // one (from the video's server or an add-on), then any other language.
    fun english(it: Subtitle) = PlayerSubtitleUtils.matchesLanguageCode(it.lang, "en")
    val candidates = available.filterNot { NachosSubtitles.isTranslation(it) }
    val nachos = runCatching {
        EntryPointAccessors.fromApplication(context.applicationContext, NachosSubtitlesEntryPoint::class.java).nachosSubtitles()
    }.getOrNull() ?: return
    // With nothing here to translate from, the server looks for an Arabic or English subtitle
    // for this movie or episode itself (it knows the title from the subtitle search).
    val lookup = nachos.currentLookup
    val source = candidates.firstOrNull { it.id.startsWith(NachosSubtitles.ID_PREFIX) && english(it) }
        ?: candidates.firstOrNull { english(it) }
        ?: candidates.firstOrNull { !PlayerSubtitleUtils.isUnknownLanguage(it.lang) }
        ?: lookup?.let { l ->
            Subtitle(id = "lookup:${l.imdbId}:${l.season ?: ""}:${l.episode ?: ""}", url = "", lang = "en", addonName = "Nachos", addonLogo = null)
        }
        ?: run {
            Log.i(PlayerRuntimeController.TAG, "Hebrew translation: no subtitle to translate from")
            return
        }
    if (nachosTranslationKey == source.id && nachosTranslationJob?.isActive == true) return
    nachosTranslationJob?.cancel()
    nachosTranslationKey = source.id
    val displayTitle = state.contentName ?: title
    nachosTranslationJob = scope.launch {
        _uiState.update { it.copy(nachosTranslationProgress = 0.02f) }
        val translated = try {
            // A subtitle that can't be downloaded here is no dead end: the server finds another.
            val text = if (source.id.startsWith(NachosSubtitles.ID_PREFIX) || source.url.isBlank()) null
            else runCatching { downloadSubtitleBody(source.url, source.lang, source.headers) }.getOrNull()
            val durationMs = runCatching { _exoPlayer?.duration }.getOrNull()?.takeIf { it > 0 }
            nachos.translateToHebrew(source, displayTitle, sourceText = text, durationMs = durationMs) { done, total ->
                if (total > 0) _uiState.update { it.copy(nachosTranslationProgress = done.toFloat() / total) }
            }
        } catch (e: CancellationException) {
            _uiState.update { it.copy(nachosTranslationProgress = null) }
            throw e
        } catch (e: Exception) {
            Log.w(PlayerRuntimeController.TAG, "Hebrew translation failed: ${e.javaClass.simpleName}")
            null
        }
        _uiState.update { it.copy(nachosTranslationProgress = null) }
        if (translated == null) {
            when (nachos.lastError) {
                "translation_not_configured", "translation_key_invalid", "translation_model_unavailable" ->
                    showNachosToast(com.nuvio.tv.R.string.nachos_translation_not_configured)
                // The reason in short (e.g. "translation_busy", "source_unusable", "network"), so a
                // failure on the TV can be told apart from what the dashboard's test shows.
                else -> runCatching {
                    val reason = nachos.lastError ?: "unknown"
                    val text = com.nuvio.tv.nachos.nachosLocalized(context).getString(com.nuvio.tv.R.string.nachos_translation_failed_reason, reason)
                    android.widget.Toast.makeText(context.applicationContext, text, android.widget.Toast.LENGTH_LONG).show()
                }
            }
            return@launch
        }
        // Still the same title, and still nothing Hebrew? Then offer (and pick) the translation.
        if (nachosTranslationKey != source.id) return@launch
        val now = _uiState.value
        if (now.addonSubtitles.none { it.id == source.id }) return@launch
        if (now.addonSubtitles.any { it.id == translated.id }) return@launch
        _uiState.update { it.copy(addonSubtitles = listOf(translated) + it.addonSubtitles) }
        tryAutoSelectPreferredSubtitleFromAvailableTracks()
    }
}

private fun PlayerRuntimeController.showNachosToast(message: Int) {
    runCatching {
        android.widget.Toast.makeText(context.applicationContext, message, android.widget.Toast.LENGTH_LONG).show()
    }
}

/**
 * Nachos "out of sync?": the first press syncs the chosen subtitle again by the audio (speech
 * timing); the next presses switch to the next subtitle of the same language (also synced
 * automatically). A built-in track inside the video switches to the best downloaded one.
 */
private val nachosFixTries = mutableMapOf<String, Int>()

internal fun PlayerRuntimeController.nachosFixSubtitle() {
    val state = _uiState.value
    val current = state.selectedAddonSubtitle
    if (current != null) {
        val tries = nachosFixTries[current.url] ?: 0
        nachosFixTries[current.url] = tries + 1
        if (tries == 0) {
            // Remembered for everyone: this subtitle goes last for this file from now on.
            val filename = currentFilename
            runCatching {
                EntryPointAccessors.fromApplication(context.applicationContext, NachosSubtitlesEntryPoint::class.java).nachosSubtitles()
            }.getOrNull()?.let { nachos -> scope.launch { runCatching { nachos.reportOutOfSync(current, filename) } } }
            applySubtitleSyncAction(SubtitleSyncAction.FORCE_AUDIO)
            return
        }
    }
    val language = current?.lang
        ?: state.subtitleTracks.firstOrNull { it.isSelected }?.language
        ?: "he"
    val next = state.addonSubtitles.firstOrNull { candidate ->
        candidate.url != current?.url &&
            (nachosFixTries[candidate.url] ?: 0) == 0 &&
            PlayerSubtitleUtils.matchesLanguageCode(candidate.lang, PlayerSubtitleUtils.normalizeLanguageCode(language))
    } ?: return
    nachosFixTries[next.url] = 0
    onEvent(PlayerEvent.OnSelectAddonSubtitle(next))
}
