package com.nuvio.tv.livetv.ui

import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt

/**
 * Nachos: places a layer (the guide's video window, its frame) at screen position [x], [y] measured
 * from the top-left, the same in Hebrew and English. Bounds read with boundsInRoot/boundsInWindow
 * are always from the top-left; a plain offset inside a mirrored (Hebrew) screen would count from
 * the right and put the video on the wrong side.
 */
fun Modifier.nachosAbsolutePlace(x: Float, y: Float): Modifier = this
    .fillMaxSize()
    .wrapContentSize(AbsoluteAlignment.TopLeft, unbounded = true)
    .absoluteOffset { IntOffset(x.roundToInt(), y.roundToInt()) }
