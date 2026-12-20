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
    val wantsHebrew = subtitleLanguageTargets().firstOrNull()
        ?.let { PlayerSubtitleUtils.matchesLanguageCode(it, "he") } == true
    if (!wantsHebrew) return
    val state = _uiState.value
    val hasHebrew = available.any { PlayerSubtitleUtils.matchesLanguageCode(it.lang, "he") } ||
        state.subtitleTracks.any { PlayerSubtitleUtils.matchesLanguageCode(it.language, "he") }
    if (hasHebrew) return
    // The best built-in English subtitle (the list is ranked against the video file).
    val source = available.firstOrNull {
        it.id.startsWith(NachosSubtitles.ID_PREFIX) && !NachosSubtitles.isTranslation(it) &&
            PlayerSubtitleUtils.matchesLanguageCode(it.lang, "en")
    } ?: return
    if (nachosTranslationKey == source.id && nachosTranslationJob?.isActive == true) return

    val nachos = runCatching {
        EntryPointAccessors.fromApplication(context.applicationContext, NachosSubtitlesEntryPoint::class.java).nachosSubtitles()
    }.getOrNull() ?: return
    nachosTranslationJob?.cancel()
    nachosTranslationKey = source.id
    val displayTitle = state.contentName ?: title
    nachosTranslationJob = scope.launch {
        val translated = try {
            nachos.translateToHebrew(source, displayTitle)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(PlayerRuntimeController.TAG, "Hebrew translation failed: ${e.javaClass.simpleName}")
            null
        }
        if (translated == null) return@launch
        // Still the same title, and still nothing Hebrew? Then offer (and pick) the translation.
        if (nachosTranslationKey != source.id) return@launch
        val now = _uiState.value
        if (now.addonSubtitles.none { it.id == source.id }) return@launch
        if (now.addonSubtitles.any { it.id == translated.id }) return@launch
        _uiState.update { it.copy(addonSubtitles = listOf(translated) + it.addonSubtitles) }
        tryAutoSelectPreferredSubtitleFromAvailableTracks()
    }
}
