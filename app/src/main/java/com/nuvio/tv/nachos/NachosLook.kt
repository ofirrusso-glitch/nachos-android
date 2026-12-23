package com.nuvio.tv.nachos

import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.nuvio.tv.ui.theme.NuvioTheme
import kotlin.math.hypot
import kotlinx.coroutines.delay

/**
 * The look the whole app shares: a deep navy page with a teal light above and a violet one below,
 * glass cards with a thin light edge, and on Home the colour of the focused artwork.
 *
 * A television draws these pages again on every frame of a scroll, so each light is one small picture
 * made once and stretched over the page: no blur, no layers, no gradient worked out per frame.
 */
object NachosLook {
    private const val WIDE = 160
    private const val HIGH = 90
    private val teal = Color(0xFF17808C)

    private data class PageKey(val background: Color, val top: Color, val bottom: Color)

    @Volatile private var page: Pair<PageKey, ImageBitmap>? = null

    /** How much of a light reaches a place: 1 at its centre, 0 from [reach] on, with a soft edge. */
    internal fun light(x: Float, y: Float, centreX: Float, centreY: Float, reach: Float): Float {
        val near = (1f - hypot(x - centreX, y - centreY) / reach).coerceIn(0f, 1f)
        return near * near * (3f - 2f * near)
    }

    /** The page for text that starts on the left; right-to-left pages show it mirrored. */
    internal fun page(background: Color, blue: Color, violet: Color): ImageBitmap {
        val key = PageKey(background, lerp(blue, teal, 0.6f), violet)
        page?.let { if (it.first == key) return it.second }
        val made = picture { x, y ->
            val top = lerp(background, key.top, 0.30f * light(x, y, 1.45f, -0.10f, 1.30f))
            lerp(top, key.bottom, 0.34f * light(x, y, 0.10f, 1.10f, 1.15f))
        }
        page = key to made
        return made
    }

    /** Where the artwork's colour falls on Home: the corner the text starts in, and along the bottom. */
    internal val glow: ImageBitmap by lazy {
        picture { x, y ->
            val corner = 0.80f * light(x, y, 0f, 1f, 1.35f)
            val floor = 0.45f * ((y - 0.5f) * 2f).coerceIn(0f, 1f)
            Color.White.copy(alpha = 1f - (1f - corner) * (1f - floor))
        }
    }

    /** x runs from 0 to 1.78 and y from 0 to 1, so that a light is round on a television. */
    private fun picture(colour: (Float, Float) -> Color): ImageBitmap {
        val pixels = IntArray(WIDE * HIGH)
        for (row in 0 until HIGH) for (column in 0 until WIDE) {
            val c = colour(column / (WIDE - 1f) * 1.78f, row / (HIGH - 1f))
            fun part(v: Float) = (v * 255f + 0.5f).toInt().coerceIn(0, 255)
            pixels[row * WIDE + column] = (part(c.alpha) shl 24) or (part(c.red) shl 16) or (part(c.green) shl 8) or part(c.blue)
        }
        return android.graphics.Bitmap.createBitmap(pixels, WIDE, HIGH, android.graphics.Bitmap.Config.ARGB_8888).asImageBitmap()
    }

    internal fun DrawScope.stretch(picture: ImageBitmap, tint: ColorFilter? = null, size: Size = this.size) {
        scale(scaleX = if (layoutDirection == LayoutDirection.Rtl) -1f else 1f, scaleY = 1f, pivot = Offset(size.width / 2f, size.height / 2f)) {
            drawImage(
                image = picture,
                dstSize = IntSize(kotlin.math.ceil(size.width).toInt(), kotlin.math.ceil(size.height).toInt()),
                colorFilter = tint,
                filterQuality = FilterQuality.Low
            )
        }
    }
}

/** How far below the top of the screen this page starts (under the menu), so that its background goes on where the one behind the menu is. */
val LocalNachosPageTop = compositionLocalOf { 0.dp }

/** What a page is painted with; [picture] null: plain [background]. */
class NachosPagePaint(private val background: Color, private val picture: ImageBitmap?, private val above: Dp) {
    /** The piece of the screen's background that lies behind this place, which is [size] big and ends where the screen ends. */
    fun paint(scope: DrawScope, size: Size = scope.size) = with(scope) {
        if (picture == null) { drawRect(background, size = size); return }
        val top = above.toPx()
        translate(0f, -top) { with(NachosLook) { stretch(picture, size = Size(size.width, size.height + top)) } }
    }
}

@Composable
fun rememberNachosPagePaint(): NachosPagePaint {
    val background = NuvioTheme.colors.Background
    val blue = NuvioTheme.colors.Secondary
    val violet = NuvioTheme.colors.SecondaryVariant
    val above = LocalNachosPageTop.current
    return remember(background, blue, violet, above) {
        // (The "pure black" setting keeps its plain black.)
        NachosPagePaint(background, if (background == Color.Black) null else NachosLook.page(background, blue, violet), above)
    }
}

/** The background of a full page: one picture for the whole screen, also where the menu floats over it. */
@Composable
fun Modifier.nachosPage(): Modifier {
    val paint = rememberNachosPagePaint()
    return drawBehind { paint.paint(this) }
}

/** A glass card: a little light over the page, stronger at the top, and a thin light edge. */
@Composable
fun Modifier.nachosGlass(shape: Shape): Modifier {
    if (NuvioTheme.colors.BackgroundCard == Color.Black) {
        return clip(shape).background(Color.Black).border(NuvioTheme.spacing.hairline, NuvioTheme.colors.Border, shape)
    }
    return clip(shape).background(GlassFill).border(1.dp, GlassEdge, shape)
}

private val GlassFill = Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.10f), Color.White.copy(alpha = 0.05f)))
private val GlassEdge = Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.24f), Color.White.copy(alpha = 0.08f)))

/**
 * The colour of the artwork behind a page, over that artwork and under the text. It waits until the
 * focus has rested, so quick moves along a row read no pictures. Nothing is drawn while [hidden].
 */
@Composable
fun NachosArtworkGlow(address: () -> String?, hidden: () -> Boolean, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val shown = address()
    var colour by remember { mutableStateOf(NachosArtColors.known(shown).deep) }
    LaunchedEffect(shown) {
        if (shown.isNullOrBlank()) {
            colour = NachosArtColors.PLAIN.deep
            return@LaunchedEffect
        }
        delay(REST_MS)
        colour = (NachosArtColors.read(context, shown) ?: NachosArtColors.PLAIN).deep
    }
    val tint = animateColorAsState(colour, tween(500), label = "artworkGlow")
    Box(modifier.fillMaxSize().drawBehind {
        if (!hidden()) with(NachosLook) { stretch(glow, ColorFilter.tint(tint.value, BlendMode.SrcIn)) }
    })
}

private const val REST_MS = 300L
