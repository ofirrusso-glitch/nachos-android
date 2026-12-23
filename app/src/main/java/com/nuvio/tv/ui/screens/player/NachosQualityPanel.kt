package com.nuvio.tv.ui.screens.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.core.player.NachosStreamChoice
import com.nuvio.tv.domain.model.Stream

/**
 * Nachos: instead of the list of sources, people pick a quality (4K, 1080p, 720p…). Nachos
 * plays the best version of that quality (the smaller file, 20 GB or less preferred).
 */
@Composable
internal fun NachosQualityPanel(
    uiState: PlayerUiState,
    focusRequester: FocusRequester,
    onSelect: (Stream) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val current = uiState.sourceAllStreams.firstOrNull { !uiState.currentStreamUrl.isNullOrBlank() && it.getStreamUrl() == uiState.currentStreamUrl }
    // Changing quality stays in the version being watched (regular or Hebrew dubbed).
    val streams = com.nuvio.tv.nachos.NachosDub.prefer(uiState.sourceAllStreams,
        current?.let(com.nuvio.tv.nachos.NachosDub::isDubbed) ?: com.nuvio.tv.nachos.NachosDub.preferDubbed)
    val qualities = NachosStreamChoice.qualities(streams)
    val currentQuality = NachosStreamChoice.qualityOf(current)
    Column(
        modifier = modifier
            .width(360.dp)
            .fillMaxHeight()
            .background(Color(0xE6101014))
            .padding(horizontal = 28.dp, vertical = 40.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = stringResource(R.string.nachos_quality_title),
            style = MaterialTheme.typography.headlineSmall,
            color = Color.White
        )
        when {
            uiState.isLoadingSourceStreams && qualities.isEmpty() -> Text(
                text = stringResource(R.string.nachos_quality_loading),
                style = MaterialTheme.typography.bodyMedium,
                color = Color.White.copy(alpha = 0.7f)
            )
            qualities.isEmpty() -> Text(
                text = stringResource(R.string.nachos_quality_none),
                style = MaterialTheme.typography.bodyMedium,
                color = Color.White.copy(alpha = 0.7f)
            )
        }
        qualities.forEachIndexed { index, quality ->
            val selected = quality == currentQuality
            Surface(
                onClick = {
                    if (selected) onClose()
                    else NachosStreamChoice.bestFor(streams, quality)?.let(onSelect)
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .then(if (index == 0) Modifier.focusRequester(focusRequester) else Modifier),
                shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(14.dp)),
                colors = ClickableSurfaceDefaults.colors(
                    containerColor = Color.White.copy(alpha = if (selected) 0.16f else 0.06f),
                    contentColor = Color.White,
                    focusedContainerColor = Color.White,
                    focusedContentColor = Color(0xFF111114)
                ),
                scale = ClickableSurfaceDefaults.scale(focusedScale = 1.02f)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(text = quality.label, style = MaterialTheme.typography.titleMedium)
                    if (selected) Text(text = "✓", style = MaterialTheme.typography.titleMedium)
                }
            }
        }
    }
    LaunchedEffect(qualities.size) {
        if (qualities.isNotEmpty()) runCatching { focusRequester.requestFocus() }
    }
}
