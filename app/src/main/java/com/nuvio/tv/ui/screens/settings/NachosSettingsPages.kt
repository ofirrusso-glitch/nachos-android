package com.nuvio.tv.ui.screens.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.nuvio.tv.R
import com.nuvio.tv.nachos.NachosPlay
import com.nuvio.tv.nachos.NachosSettings
import com.nuvio.tv.nachos.NachosSettingsRules
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.Locale
import javax.inject.Inject
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** The settings that follow the person to every device, under their shared names (CONTRACT-v30 §6). */
@HiltViewModel
class NachosSettingsViewModel @Inject constructor(private val settings: NachosSettings) : ViewModel() {
    val values: StateFlow<Map<String, Any?>> = settings.changes
        .map { settings.current().mapValues { NachosSettingsRules.value(it.value) } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    fun set(key: String, value: Any, afterMs: Long = 0L) {
        viewModelScope.launch {
            if (afterMs > 0) delay(afterMs)
            settings.write(key, value)
        }
    }
}

@Composable
internal fun NachosPlaybackPage(initialFocusRequester: FocusRequester?, viewModel: NachosSettingsViewModel = hiltViewModel()) {
    val values by viewModel.values.collectAsStateWithLifecycle()
    NachosPlaybackPage(values, initialFocusRequester) { key, value -> viewModel.set(key, value) }
}

@Composable
internal fun NachosPlaybackPage(values: Map<String, Any?>, initialFocusRequester: FocusRequester?, set: (String, Any) -> Unit) =
    NachosPage(stringResource(R.string.settings_playback), stringResource(R.string.nachos_set_everywhere)) {
        Switch(values, "play.autoNext", R.string.nachos_set_auto_next, R.string.nachos_set_auto_next_sub, set, first(initialFocusRequester))
        Switch(values, "play.autoSkip", R.string.nachos_set_auto_skip, R.string.nachos_set_auto_skip_sub, set)
        val seconds = NachosPlay.STEPS.map { it to stringResource(R.string.nachos_set_seconds, it) }
        Choice(values, "play.seekStep", R.string.nachos_set_seek_step, R.string.nachos_set_seek_step_sub, seconds, set)
        Switch(values, "play.seekPreviews", R.string.nachos_set_seek_previews, R.string.nachos_set_seek_previews_sub, set)
        Choice(values, "play.speed", R.string.nachos_set_speed, R.string.nachos_set_speed_sub, NachosPlay.SPEEDS.map { it.toDouble() to NachosSettingsRules.text(it) + "×" }, set)
        val audio = listOf("original" to stringResource(R.string.nachos_set_audio_original), "system" to stringResource(R.string.nachos_set_audio_system)) + languages(values["audio.language"] as? String)
        Choice(values, "audio.language", R.string.nachos_set_audio, R.string.nachos_set_audio_sub, audio, set)
    }

@Composable
internal fun NachosSubtitlesPage(initialFocusRequester: FocusRequester?, viewModel: NachosSettingsViewModel = hiltViewModel()) {
    val values by viewModel.values.collectAsStateWithLifecycle()
    NachosSubtitlesPage(values, initialFocusRequester) { key, value -> viewModel.set(key, value) }
}

@Composable
internal fun NachosSubtitlesPage(values: Map<String, Any?>, initialFocusRequester: FocusRequester?, set: (String, Any) -> Unit) =
    NachosPage(stringResource(R.string.nachos_set_subtitles), stringResource(R.string.nachos_set_everywhere)) {
        Switch(values, "subtitles.on", R.string.nachos_set_subtitles_on, R.string.nachos_set_subtitles_on_sub, set, first(initialFocusRequester))
        Choice(values, "subtitles.language", R.string.nachos_set_subtitles_language, null, languages(values["subtitles.language"] as? String), set)
        Choice(values, "subtitles.size", R.string.nachos_set_subtitles_size, null, SIZES.map { it to "$it%" }, set)
        val colors = listOf("#ffffff" to R.string.nachos_set_white, "#ffff00" to R.string.nachos_set_yellow, "#d0d0d0" to R.string.nachos_set_grey, "#00ffff" to R.string.nachos_set_cyan)
        Choice(values, "subtitles.color", R.string.nachos_set_subtitles_color, null, colors.map { it.first to stringResource(it.second) }, set)
        Choice(values, "subtitles.background", R.string.nachos_set_subtitles_background, null, COVERS.map { it to if (it == 0) stringResource(R.string.nachos_set_none) else "$it%" }, set)
        Switch(values, "subtitles.outline", R.string.nachos_set_subtitles_outline, null, set)
        Switch(values, "subtitles.shadow", R.string.nachos_set_subtitles_shadow, null, set)
        Switch(values, "subtitles.bold", R.string.nachos_set_subtitles_bold, null, set)
    }

@Composable
internal fun NachosPosterSizeRow(values: Map<String, Any?>, set: (Any) -> Unit) {
    val sizes = listOf("small" to R.string.nachos_set_small, "medium" to R.string.nachos_set_medium, "large" to R.string.nachos_set_large)
    Choice(values, "look.posterSize", R.string.nachos_set_poster_size, null, sizes.map { it.first to stringResource(it.second) }, { _, value -> set(value) })
}

private val SIZES = listOf(75, 100, 125, 150, 175, 200)
private val COVERS = listOf(0, 25, 50, 75, 100)

private fun first(requester: FocusRequester?): Modifier = if (requester != null) Modifier.focusRequester(requester) else Modifier

/** The languages to choose from, each in its own name, with the one in use even when it isn't a usual one. */
private fun languages(now: String?): List<Pair<String, String>> =
    (listOf("he", "en", "ar", "ru", "fr", "es") + listOfNotNull(now?.takeIf { it.length in 2..3 })).distinct().map { code ->
        val locale = Locale.forLanguageTag(code)
        code to locale.getDisplayLanguage(locale).replaceFirstChar { it.uppercase() }
    }

@Composable
private fun NachosPage(title: String, subtitle: String, content: @Composable ColumnScope.() -> Unit) {
    val scroll = rememberScrollState()
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            SettingsDetailHeader(title = title, subtitle = subtitle)
            SettingsGroupCard(modifier = Modifier.fillMaxWidth(), content = content)
        }
        SettingsVerticalScrollIndicators(state = scroll)
    }
}

@Composable
private fun Switch(values: Map<String, Any?>, key: String, title: Int, detail: Int?, set: (String, Any) -> Unit, modifier: Modifier = Modifier) {
    val on = values[key] as? Boolean ?: (NachosSettingsRules.DEFAULTS[key] == "true")
    SettingsToggleRow(title = stringResource(title), subtitle = detail?.let { stringResource(it) }, checked = on, onToggle = { set(key, !on) }, modifier = modifier)
}

@Composable
private fun Choice(values: Map<String, Any?>, key: String, title: Int, detail: Int?, options: List<Pair<Any, String>>, set: (String, Any) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val now = values[key] ?: NachosSettingsRules.DEFAULTS[key]?.let(NachosSettingsRules::value)
    fun same(a: Any?, b: Any?) = if (a is Number && b is Number) a.toDouble() == b.toDouble() else a == b
    val chosen = options.firstOrNull { same(it.first, now) }
    // A value another device set that isn't in this list is still shown as it is.
    SettingsActionRow(title = stringResource(title), subtitle = detail?.let { stringResource(it) }, value = chosen?.second ?: now?.toString(), onClick = { open = true })
    if (open) SettingsSingleChoiceDialog(
        title = stringResource(title),
        options = options.map { SettingsPickerOption<Any?>(it.first, it.second) },
        selectedValue = chosen?.first,
        onOptionSelected = { value -> open = false; if (value != null) set(key, value) },
        onDismiss = { open = false }
    )
}
