package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.ui.theme.NuvioTheme

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.tv.material3.Border
import androidx.tv.material3.Glow
import com.nuvio.tv.nachos.rememberNachosArtColors
import androidx.tv.material3.Card
import androidx.tv.material3.CardDefaults
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import androidx.compose.ui.platform.LocalContext
import com.nuvio.tv.domain.model.MetaCastMember
import android.text.format.DateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.delay
import androidx.compose.ui.res.stringResource
import com.nuvio.tv.R
import com.nuvio.tv.ui.util.contentTextDirection
import com.nuvio.tv.ui.util.localizeEpisodeTitle
import com.nuvio.tv.ui.util.toAbsoluteAlignment

@Composable
fun PauseOverlay(
    visible: Boolean,
    onClose: () -> Unit,
    title: String,
    logo: String?,
    episodeTitle: String?,
    season: Int?,
    episode: Int?,
    year: String?,
    type: String?,
    description: String?,
    cast: List<MetaCastMember>,
    modifier: Modifier = Modifier,
    backdrop: String? = null,
    showClock: Boolean = true
) {
    var selectedCastMember by remember { mutableStateOf<MetaCastMember?>(null) }
    // Nachos: the title's own artwork and colours, read only once the screen shows.
    var shownBackdrop by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(visible, backdrop) { if (visible) shownBackdrop = backdrop?.takeIf { it.isNotBlank() } }
    val colors = rememberNachosArtColors(shownBackdrop)
    val deep by animateColorAsState(colors.deep, tween(500), label = "pauseDeep")

    PlayerOverlayScaffold(
        visible = visible,
        onDismiss = onClose,
        modifier = modifier,
        captureKeys = false,
        dismissOnBackgroundClick = true,
        contentPadding = androidx.compose.foundation.layout.PaddingValues(
            start = NuvioTheme.spacing.huge,
            end = NuvioTheme.spacing.huge,
            top = 40.dp,
            bottom = 36.dp
        ),
        overlayTint = Color.Transparent,
        background = { PauseArtwork(shownBackdrop, deep) },
        topEndContent = {
            if (showClock) {
                PauseOverlayClock()
            }
        }
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.Bottom
        ) {
            if (selectedCastMember != null) {
                CastDetailView(
                    member = selectedCastMember!!,
                    onBack = { selectedCastMember = null }
                )
            } else {
                PauseMetadataView(
                    title = title,
                    logo = logo,
                    episodeTitle = episodeTitle,
                    season = season,
                    episode = episode,
                    year = year,
                    type = type,
                    description = description,
                    cast = cast,
                    accent = colors.accent,
                    onCastSelected = { selectedCastMember = it }
                )
            }
        }
    }
}

@Composable
private fun PauseOverlayClock(modifier: Modifier = Modifier) {
    var nowMillis by remember { mutableStateOf(System.currentTimeMillis()) }
    val context = LocalContext.current
    val formatter = remember(context) { DateFormat.getTimeFormat(context) }

    LaunchedEffect(Unit) {
        while (true) {
            val current = System.currentTimeMillis()
            nowMillis = current
            val delayMs = (60_000L - (current % 60_000L)).coerceAtLeast(1_000L)
            delay(delayMs)
        }
    }

    Text(
        text = formatter.format(Date(nowMillis)),
        style = MaterialTheme.typography.headlineSmall.copy(
            fontWeight = FontWeight.Normal,
            fontSize = 34.sp
        ),
        color = Color.White.copy(alpha = 0.95f),
        modifier = modifier
    )
}

@Composable
private fun PauseMetadataView(
    title: String,
    logo: String?,
    episodeTitle: String?,
    season: Int?,
    episode: Int?,
    year: String?,
    type: String?,
    description: String?,
    cast: List<MetaCastMember>,
    accent: Color,
    onCastSelected: (MetaCastMember) -> Unit
) {
    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.Bottom
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = stringResource(R.string.pause_you_are_watching),
                style = MaterialTheme.typography.titleMedium,
                color = Color.White.copy(alpha = 0.82f)
            )

            Spacer(modifier = Modifier.height(NuvioTheme.spacing.md))

            if (!logo.isNullOrBlank()) {
                var logoFailed by remember(logo) { mutableStateOf(false) }
                if (!logoFailed) {
                    AsyncImage(
                        model = ImageRequest.Builder(LocalContext.current)
                            .data(logo)
                            .memoryCacheKey(logo)
                            .crossfade(true)
                            .build(),
                        contentDescription = title,
                        contentScale = ContentScale.Fit,
                        alignment = Alignment.BottomStart,
                        modifier = Modifier.height(104.dp).widthIn(max = 360.dp),
                        onError = { logoFailed = true }
                    )
                } else {
                    Text(
                        text = title,
                        modifier = Modifier.align(title.contentTextDirection().toAbsoluteAlignment()),
                        style = MaterialTheme.typography.displaySmall.copy(fontWeight = FontWeight.Bold),
                        color = Color.White,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            } else {
                Text(
                    text = title,
                    modifier = Modifier.align(title.contentTextDirection().toAbsoluteAlignment()),
                    style = MaterialTheme.typography.displaySmall.copy(fontWeight = FontWeight.Bold),
                    color = Color.White,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (!year.isNullOrBlank()) {
                val episodeLabel = if (type in listOf("series", "tv") && season != null && episode != null) {
                    " • " + stringResource(R.string.season_episode_format, season, episode)
                } else {
                    ""
                }

                Text(
                    text = "$year$episodeLabel",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White.copy(alpha = 0.92f),
                    modifier = Modifier.padding(top = NuvioTheme.spacing.md)
                )
            }

            if (!episodeTitle.isNullOrBlank()) {
                val context = LocalContext.current
                Text(
                    text = episodeTitle.localizeEpisodeTitle(context),
                    style = MaterialTheme.typography.titleLarge,
                    color = Color.White,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = NuvioTheme.spacing.md)
                )
            }

            if (!description.isNullOrBlank()) {
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodyLarge.copy(
                        textDirection = description.contentTextDirection()
                    ),
                    color = Color.White.copy(alpha = 0.86f),
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                    // (Short lines: easier to read, and the artwork stays free.)
                    modifier = Modifier.padding(top = NuvioTheme.spacing.md).widthIn(max = 460.dp)
                )
            }

            if (cast.isNotEmpty()) {
                Spacer(modifier = Modifier.height(NuvioTheme.spacing.xl))

                Text(
                    text = stringResource(R.string.pause_cast_label),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White.copy(alpha = 0.92f)
                )

                Spacer(modifier = Modifier.height(NuvioTheme.spacing.md))

                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    content = {
                        itemsIndexed(mergePauseCast(cast).take(10)) { index, member ->
                            CastPortrait(member = member, index = index, accent = accent, onClick = { onCastSelected(member) })
                        }
                    }
                )
            }
        }
    }
}

/** The title's artwork over the paused picture, going down into its own dark colour where the words are. */
@Composable
private fun PauseArtwork(backdrop: String?, deep: Color) {
    Box(Modifier.fillMaxSize()) {
        if (backdrop != null) {
            AsyncImage(
                model = ImageRequest.Builder(LocalContext.current).data(backdrop).crossfade(350).build(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                alignment = Alignment.TopCenter,
                modifier = Modifier.fillMaxSize()
            )
        }
        Box(
            Modifier.fillMaxSize().drawWithCache {
                val rtl = layoutDirection == LayoutDirection.Rtl
                val side = Brush.horizontalGradient(
                    0f to deep.copy(alpha = 0.94f), 0.34f to deep.copy(alpha = 0.72f), 0.68f to deep.copy(alpha = 0.10f), 1f to Color.Transparent,
                    startX = if (rtl) size.width else 0f, endX = if (rtl) 0f else size.width
                )
                val bottom = Brush.verticalGradient(
                    0f to Color.Black.copy(alpha = 0.28f), 0.22f to Color.Transparent, 0.48f to deep.copy(alpha = 0.12f),
                    0.70f to deep.copy(alpha = 0.80f), 1f to deep.copy(alpha = 0.98f)
                )
                onDrawBehind { drawRect(side); drawRect(bottom) }
            }
        )
    }
}

/** Bright, different grounds for the portraits, one after the other. */
private val PortraitGrounds = listOf(
    Color(0xFF6E8BFF), Color(0xFFF2A33C), Color(0xFF8D5BF0), Color(0xFFEFC93A), Color(0xFF3F9BF0),
    Color(0xFFEE4B4B), Color(0xFF4CC46A), Color(0xFFB347E6), Color(0xFFF07E3C), Color(0xFF2FB9B3)
)

@Composable
private fun CastPortrait(
    member: MetaCastMember,
    index: Int,
    accent: Color,
    onClick: () -> Unit
) {
    val ground = PortraitGrounds[index % PortraitGrounds.size]
    val shape = RoundedCornerShape(18.dp)
    Column(modifier = Modifier.width(104.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Card(
            onClick = onClick,
            colors = CardDefaults.colors(containerColor = ground, focusedContainerColor = ground),
            shape = CardDefaults.shape(shape = shape),
            border = CardDefaults.border(
                border = Border(BorderStroke(1.dp, Color.White.copy(alpha = 0.18f)), shape = shape),
                focusedBorder = Border(BorderStroke(3.dp, Color.White), shape = shape)
            ),
            glow = CardDefaults.glow(focusedGlow = Glow(accent, 18.dp)),
            modifier = Modifier.size(104.dp)
        ) {
            Box(
                Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(ground, lerp(ground, Color.Black, 0.45f)))),
                contentAlignment = Alignment.Center
            ) {
                var failed by remember(member.photo) { mutableStateOf(false) }
                if (!member.photo.isNullOrBlank() && !failed) {
                    AsyncImage(
                        model = ImageRequest.Builder(LocalContext.current).data(member.photo).crossfade(true).build(),
                        contentDescription = member.name,
                        contentScale = ContentScale.Crop,
                        // Portraits are tall: the face is in their upper part.
                        alignment = BiasAlignment(0f, -0.6f),
                        onError = { failed = true },
                        modifier = Modifier.fillMaxSize()
                    )
                    // A breath of the ground's colour ties the photos, all different, into one row.
                    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0.55f to Color.Transparent, 1f to ground.copy(alpha = 0.42f))))
                } else {
                    Text(
                        text = member.name.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.let { w -> listOfNotNull(w.firstOrNull(), w.drop(1).lastOrNull()) }
                            .joinToString("") { it.take(1) }.uppercase(),
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White.copy(alpha = 0.92f)
                    )
                }
            }
        }
        Text(
            text = member.name,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
            color = Color.White,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 8.dp)
        )
        if (!member.character.isNullOrBlank()) {
            Text(
                text = member.character,
                style = MaterialTheme.typography.bodySmall,
                color = Color.White.copy(alpha = 0.66f),
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun CastDetailView(
    member: MetaCastMember,
    onBack: () -> Unit
) {
    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.Center
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onBack)
                .semantics { role = Role.Button }
                .padding(bottom = 28.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = null,
                tint = NuvioTheme.colors.TextSecondary,
                modifier = Modifier.size(NuvioTheme.spacing.xl)
            )
            Spacer(modifier = Modifier.width(NuvioTheme.spacing.md))
            Text(
                text = stringResource(R.string.pause_back_to_details),
                style = MaterialTheme.typography.bodyMedium,
                color = NuvioTheme.colors.TextSecondary
            )
        }

        Row(
            verticalAlignment = Alignment.Top
        ) {
            if (!member.photo.isNullOrBlank()) {
                AsyncImage(
                    model = ImageRequest.Builder(LocalContext.current)
                        .data(member.photo)
                        .crossfade(true)
                        .build(),
                    contentDescription = member.name,
                    modifier = Modifier
                        .size(width = 160.dp, height = 240.dp)
                        .clip(RoundedCornerShape(NuvioTheme.radii.xl)),
                    contentScale = ContentScale.Crop
                )

                Spacer(modifier = Modifier.width(28.dp))
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = member.name,
                    style = MaterialTheme.typography.headlineMedium,
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )

                if (!member.character.isNullOrBlank()) {
                    Text(
                        text = stringResource(R.string.pause_as_character, member.character ?: ""),
                        style = MaterialTheme.typography.bodyLarge,
                        color = NuvioTheme.colors.TextSecondary,
                        modifier = Modifier.padding(top = NuvioTheme.spacing.sm),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

/**
 * Directors, writers and actors arrive as one list, so a person credited more than once (for example
 * a director who also acts) would get one chip per credit. Keep one entry per person, in first-seen
 * order, with their roles joined.
 */
internal fun mergePauseCast(cast: List<MetaCastMember>): List<MetaCastMember> {
    val merged = LinkedHashMap<String, MetaCastMember>()
    for (member in cast) {
        val key = member.tmdbId?.let { "tmdb:$it" } ?: "name:${member.name.trim().lowercase()}"
        val existing = merged[key]
        if (existing == null) {
            merged[key] = member
            continue
        }
        val roles = listOfNotNull(existing.character, member.character)
            .flatMap { it.split(" / ") }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }
        merged[key] = existing.copy(
            character = roles.joinToString(" / ").ifEmpty { null },
            photo = existing.photo ?: member.photo
        )
    }
    return merged.values.toList()
}
