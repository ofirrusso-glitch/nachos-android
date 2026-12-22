package com.nuvio.tv.nachos

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text

/**
 * A white number with a dark shadow in the top corner of the poster. Posters carry their own title at
 * the bottom, which stays readable, and the tag in the middle of the top edge stays clear of it.
 */
@Composable
fun NachosRankNumber(rank: Int, height: Dp, modifier: Modifier = Modifier) {
    val size = (height.value * if (rank >= 10) 0.115f else 0.15f).coerceIn(20f, 60f)
    Text(
        text = rank.toString(),
        modifier = modifier.padding(start = 5.dp),
        style = TextStyle(
            color = Color.White,
            fontSize = size.sp,
            fontWeight = FontWeight.Black,
            shadow = Shadow(color = Color.Black.copy(alpha = 0.85f), offset = Offset(0f, 3f), blurRadius = 8f)
        ),
        maxLines = 1,
        overflow = TextOverflow.Visible
    )
}
