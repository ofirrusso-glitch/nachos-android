package com.nuvio.tv.ui.components

import androidx.compose.foundation.background
import androidx.compose.material.icons.filled.Lock
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import coil3.request.ImageRequest
import com.nuvio.tv.core.image.collectionCover
import com.nuvio.tv.domain.model.CollectionFolder

fun collectionFolderCardImageUrl(
    folder: CollectionFolder,
    isFocused: Boolean
): String? {
    // GIF URL is only used as an animated overlay on focus (when focusGifEnabled is true).
    // When focusGifEnabled is off, fall back to cover image only — don't use the GIF
    // as a static poster since it would still animate via Coil's GIF decoder.
    return firstNonBlank(folder.coverImageUrl)
}

@Composable
internal fun rememberCollectionFolderCover(url: String?): ImageRequest? {
    val context = LocalContext.current
    return remember(context, url) {
        url?.let { ImageRequest.Builder(context).data(it).collectionCover().build() }
    }
}

private fun firstNonBlank(vararg candidates: String?): String? {
    return candidates.firstOrNull { !it.isNullOrBlank() }?.trim()
}

/**
 * A folder card that is just its name on a soft colour (Tidy View's genres): the colour fades
 * into the theme's card colour, so it follows the theme like every other card.
 */
@Composable
fun TextFolderCardFace(
    title: String,
    tint: Long,
    modifier: androidx.compose.ui.Modifier = androidx.compose.ui.Modifier,
    locked: Boolean = false,
    /** Nachos: artwork behind the name (genres, decades, awards), Apple TV style. */
    imageUrl: String? = null
) {
    val color = androidx.compose.ui.graphics.Color(tint)
    val black = androidx.compose.ui.graphics.Color.Black
    val white = androidx.compose.ui.graphics.Color.White
    androidx.compose.foundation.layout.BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(androidx.compose.ui.graphics.Brush.linearGradient(listOf(color, androidx.compose.ui.graphics.lerp(color, black, 0.62f)))),
        contentAlignment = androidx.compose.ui.Alignment.Center
    ) {
        val size = (maxHeight.value * 0.2f).coerceIn(14f, 30f)
        if (!imageUrl.isNullOrBlank()) {
            coil3.compose.AsyncImage(
                model = imageUrl,
                contentDescription = null,
                contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                modifier = androidx.compose.ui.Modifier.fillMaxSize()
            )
            // The card's colour rises from the corner the name sits in, so the name always reads.
            androidx.compose.foundation.layout.Box(
                androidx.compose.ui.Modifier.fillMaxSize().background(
                    androidx.compose.ui.graphics.Brush.verticalGradient(
                        0f to androidx.compose.ui.graphics.Color.Transparent,
                        0.45f to color.copy(alpha = 0.18f),
                        1f to androidx.compose.ui.graphics.lerp(color, black, 0.35f).copy(alpha = 0.92f)
                    )
                )
            )
            androidx.tv.material3.Text(
                text = title,
                fontSize = (size * 1.05f).sp,
                lineHeight = (size * 1.15f).sp,
                fontWeight = androidx.compose.ui.text.font.FontWeight.ExtraBold,
                color = white,
                maxLines = 2,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                style = androidx.compose.ui.text.TextStyle(shadow = androidx.compose.ui.graphics.Shadow(black.copy(alpha = 0.6f), blurRadius = 8f)),
                modifier = androidx.compose.ui.Modifier
                    .align(androidx.compose.ui.Alignment.BottomStart)
                    .padding(horizontal = 16.dp, vertical = 12.dp)
            )
            return@BoxWithConstraints
        }
        // A soft glass shine across the top.
        androidx.compose.foundation.layout.Box(
            androidx.compose.ui.Modifier.fillMaxSize().background(
                androidx.compose.ui.graphics.Brush.verticalGradient(listOf(white.copy(alpha = 0.16f), androidx.compose.ui.graphics.Color.Transparent))
            )
        )
        androidx.compose.foundation.layout.Column(horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
        if (locked) androidx.tv.material3.Icon(
            androidx.compose.material.icons.Icons.Default.Lock, contentDescription = null,
            tint = com.nuvio.tv.ui.theme.NuvioTheme.colors.TextSecondary,
            modifier = androidx.compose.ui.Modifier.padding(bottom = 4.dp).size((size * 0.9f).dp)
        )
        androidx.tv.material3.Text(
            text = title,
            fontSize = (size * 1.15f).sp,
            lineHeight = (size * 1.2f).sp,
            fontWeight = androidx.compose.ui.text.font.FontWeight.Black,
            color = white,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            maxLines = 2,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            modifier = androidx.compose.ui.Modifier.padding(horizontal = 12.dp)
        )
        }
    }
}
