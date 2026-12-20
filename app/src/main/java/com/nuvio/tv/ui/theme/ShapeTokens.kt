package com.nuvio.tv.ui.theme

import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

@Immutable
data class NuvioRadiusTokens(
    val none: Dp,
    val xxs: Dp,
    val xs: Dp,
    val sm: Dp,
    val md: Dp,
    val lg: Dp,
    val xl: Dp,
    val xxl: Dp,
    val panel: Dp,
    val full: Dp
)

@Immutable
data class NuvioShapeTokens(
    val posterCard: Shape,
    val backdropCard: Shape,
    val collectionCard: Shape,
    val button: Shape,
    val iconButton: Shape,
    val chip: Shape,
    val badge: Shape,
    val dialog: Shape,
    val sidePanel: Shape,
    val sidebar: Shape,
    val navItem: Shape,
    val progress: Shape,
    val slider: Shape,
    val field: Shape,
    val menu: Shape,
    val circle: Shape
)

object NuvioRadii {
    val tokens = NuvioRadiusTokens(
        none = 0.dp,
        xxs = 2.dp,
        xs = 4.dp,
        sm = 8.dp,
        md = 12.dp,
        lg = 14.dp,
        xl = 16.dp,
        xxl = 20.dp,
        panel = 28.dp,
        full = 999.dp
    )
}

/** Nachos: tvOS metrics of the Apple apps — cards 18, squircle buttons 20, panels 28. */
object NuvioShapes {
    val tokens = NuvioShapeTokens(
        posterCard = RoundedCornerShape(18.dp),
        backdropCard = RoundedCornerShape(18.dp),
        collectionCard = RoundedCornerShape(18.dp),
        button = RoundedCornerShape(NuvioRadii.tokens.xxl),
        iconButton = RoundedCornerShape(NuvioRadii.tokens.xxl),
        chip = RoundedCornerShape(NuvioRadii.tokens.lg),
        badge = RoundedCornerShape(NuvioRadii.tokens.sm),
        dialog = RoundedCornerShape(NuvioRadii.tokens.panel),
        sidePanel = RoundedCornerShape(NuvioRadii.tokens.panel),
        sidebar = RoundedCornerShape(30.dp),
        navItem = RoundedCornerShape(NuvioRadii.tokens.lg),
        progress = RoundedCornerShape(NuvioRadii.tokens.full),
        slider = RoundedCornerShape(NuvioRadii.tokens.full),
        field = RoundedCornerShape(NuvioRadii.tokens.lg),
        menu = RoundedCornerShape(NuvioRadii.tokens.xxl),
        circle = CircleShape
    )
}
