package com.nuvio.tv.ui.screens.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.R

private val Blue = Color(0xFF6FC3FF)
private val Green = Color(0xFF6BE3A2)
private val Amber = Color(0xFFFFC46B)

/**
 * Nachos: the one line about subtitles over the picture. It shows only when a translation is really
 * being made: how much of it is done (the server's own count, never a guess), that it is ready, or
 * why it stopped.
 */
@Composable
internal fun NachosTranslationBadge(note: NachosTranslationNote?, modifier: Modifier = Modifier) {
    // The last words stay while the line fades out.
    var last by remember { mutableStateOf(note) }
    if (note != null) last = note
    AnimatedVisibility(visible = note != null, enter = fadeIn(tween(250)), exit = fadeOut(tween(350)), modifier = modifier) {
        val shown = last ?: return@AnimatedVisibility
        val shape = RoundedCornerShape(22.dp)
        Row(
            modifier = Modifier
                .widthIn(max = 420.dp)
                .background(Color(0xD910131C), shape)
                .border(1.dp, Color.White.copy(alpha = 0.14f), shape)
                .padding(start = 14.dp, end = 18.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Mark(shown)
            Text(
                text = when (shown) {
                    is NachosTranslationNote.Working -> stringResource(if (shown.waiting) R.string.nachos_translation_waiting else R.string.nachos_translating)
                    NachosTranslationNote.Ready -> stringResource(R.string.nachos_translation_ready)
                    is NachosTranslationNote.Failed -> stringResource(shown.text)
                },
                style = MaterialTheme.typography.bodyMedium,
                color = Color.White.copy(alpha = 0.92f),
                maxLines = 3,
                modifier = Modifier.weight(1f, fill = false)
            )
            (shown as? NachosTranslationNote.Working)?.percent?.let {
                Text(text = "$it%", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, color = Blue)
            }
        }
    }
}

/** A ring that fills as the parts are done (it turns until the first one is), a tick, or a "!". */
@Composable
private fun Mark(note: NachosTranslationNote) {
    val part = (note as? NachosTranslationNote.Working)?.percent?.div(100f)
    val filled by animateFloatAsState(part ?: 0f, tween(500), label = "translated")
    val turning = if (note is NachosTranslationNote.Working && part == null) {
        rememberInfiniteTransition(label = "translating")
            .animateFloat(0f, 360f, infiniteRepeatable(tween(1_400, easing = LinearEasing), RepeatMode.Restart), label = "turn").value
    } else 0f
    Canvas(Modifier.size(22.dp)) {
        val line = Stroke(width = 2.6.dp.toPx(), cap = StrokeCap.Round)
        val w = size.width
        when (note) {
            is NachosTranslationNote.Working -> {
                drawCircle(Color.White.copy(alpha = 0.18f), radius = w / 2 - line.width / 2, style = line)
                val inset = Offset(line.width / 2, line.width / 2)
                val box = androidx.compose.ui.geometry.Size(w - line.width, w - line.width)
                drawArc(Blue, startAngle = turning - 90f, sweepAngle = if (part == null) 80f else 360f * filled, useCenter = false, topLeft = inset, size = box, style = line)
            }
            NachosTranslationNote.Ready -> {
                drawLine(Green, Offset(w * 0.16f, w * 0.54f), Offset(w * 0.41f, w * 0.78f), line.width, StrokeCap.Round)
                drawLine(Green, Offset(w * 0.41f, w * 0.78f), Offset(w * 0.86f, w * 0.26f), line.width, StrokeCap.Round)
            }
            is NachosTranslationNote.Failed -> {
                drawLine(Amber, Offset(w / 2, w * 0.18f), Offset(w / 2, w * 0.58f), line.width, StrokeCap.Round)
                drawCircle(Amber, radius = line.width * 0.62f, center = Offset(w / 2, w * 0.82f))
            }
        }
    }
}
