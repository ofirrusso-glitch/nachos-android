package com.nuvio.tv.nachos

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavHostController
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import coil3.compose.AsyncImage
import com.nuvio.tv.DrawerItem
import com.nuvio.tv.LocalContentFocusRequester
import com.nuvio.tv.LocalOpenSidebar
import com.nuvio.tv.LocalSidebarExpanded
import com.nuvio.tv.ui.navigation.NuvioNavHost
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.delay

/** Height the top bar takes (content of the main pages starts below it). */
val NachosTopBarSpace = 84.dp

/**
 * Nachos: the main menu as a bar at the top (Apple TV / Google TV style): a floating "liquid glass"
 * pill with the pages, then Settings and the profile; the clock on the other side. Up from the top
 * of a page reaches it, Down goes back into the page, Back on a main page opens it (and Back again
 * leaves the app). Mirrors itself in Hebrew.
 */
@Composable
fun NachosTopNavScaffold(
    longPressBackHeld: MutableState<Boolean>,
    navController: NavHostController,
    startDestination: String,
    currentRoute: String?,
    rootRoutes: Set<String>,
    drawerItems: List<DrawerItem>,
    selectedDrawerRoute: String?,
    activeProfileName: String,
    activeProfileColorHex: String,
    activeProfileAvatarImageUrl: String?,
    showProfileSelector: Boolean,
    onSwitchProfile: () -> Unit,
    onNavigate: (String) -> Unit,
    onDrawerRoute: (String) -> Unit,
    onExitApp: () -> Unit
) {
    val liveTvFullscreen by com.nuvio.tv.livetv.ui.LiveTvFullscreen.active.collectAsState()
    val showBar = currentRoute in rootRoutes && !liveTvFullscreen && !com.nuvio.tv.livetv.ui.LiveTvFullscreen.pending
    val pages = drawerItems.filter { !it.pinnedBottom && !it.isChild && !it.isGroup }
    val settings = drawerItems.firstOrNull { it.pinnedBottom }
    val requesters = remember(drawerItems) { drawerItems.associate { it.route to FocusRequester() } }
    val contentFocus = remember { FocusRequester() }
    var barHasFocus by remember { mutableStateOf(false) }
    var focusBarRequest by remember { mutableStateOf(0) }

    LaunchedEffect(focusBarRequest) {
        if (focusBarRequest == 0) return@LaunchedEffect
        repeat(2) { withFrameNanos { } }
        val target = selectedDrawerRoute?.let { requesters[it] } ?: pages.firstOrNull()?.let { requesters[it.route] }
        runCatching { target?.requestFocus() }
    }

    // Back on a main page: up to the bar; Back on the bar: leave (the app asks first if set to).
    BackHandler(enabled = showBar && !barHasFocus) { focusBarRequest++ }
    BackHandler(enabled = showBar && barHasFocus) {
        if (longPressBackHeld.value) return@BackHandler
        onExitApp()
    }

    // Home's and My Nachos' pictures run up behind the bar (it floats on its own soft shade); the other
    // pages start below it, on one background that is painted here for the whole screen.
    val live = currentRoute == com.nuvio.tv.ui.navigation.Screen.LiveTv.route
    val ownTop = currentRoute == com.nuvio.tv.ui.navigation.Screen.Home.route || currentRoute == com.nuvio.tv.ui.navigation.Screen.Library.route ||
        live && com.nuvio.tv.livetv.ui.ModernLook.on
    val pageTop = if (showBar && !ownTop) NachosTopBarSpace else 0.dp

    Box(Modifier.fillMaxSize().then(if (pageTop > 0.dp) Modifier.nachosPage() else Modifier)) {
        Box(
            Modifier
                .fillMaxSize()
                .padding(top = pageTop)
        ) {
            CompositionLocalProvider(
                LocalNachosPageTop provides pageTop,
                LocalSidebarExpanded provides barHasFocus,
                LocalContentFocusRequester provides contentFocus,
                LocalOpenSidebar provides { focusBarRequest++ }
            ) {
                NuvioNavHost(navController = navController, startDestination = startDestination, hideBuiltInHeaders = true)
            }
        }

        AnimatedVisibility(
            visible = showBar,
            enter = fadeIn(tween(220)) + slideInVertically(tween(260)) { -it / 2 },
            exit = fadeOut(tween(160)) + slideOutVertically(tween(200)) { -it / 2 },
            modifier = Modifier.align(Alignment.TopCenter)
        ) {
            Box(Modifier.fillMaxWidth().height(NachosTopBarSpace)) {
                // A soft dark fade behind the bar, so it reads over bright artwork. Only where there is
                // artwork: over the plain page it ended in a line that cut the page in two.
                if (pageTop == 0.dp && !live) {
                    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.55f), Color.Transparent))))
                }
                Row(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(top = 6.dp)
                        .clip(RoundedCornerShape(50))
                        .background(Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.16f), Color.White.copy(alpha = 0.07f))))
                        .border(1.dp, Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.38f), Color.White.copy(alpha = 0.06f))), RoundedCornerShape(50))
                        .padding(horizontal = 6.dp, vertical = 5.dp)
                        .onFocusChanged { barHasFocus = it.hasFocus },
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    pages.forEach { item ->
                        TopBarItem(
                            label = item.label,
                            selected = item.route == selectedDrawerRoute,
                            badge = item.badge,
                            requester = requesters.getValue(item.route),
                            onClick = {
                                onNavigate(item.route)
                                onDrawerRoute(item.route)
                            }
                        )
                    }
                    Spacer(Modifier.width(6.dp))
                    settings?.let { s ->
                        TopBarIcon(
                            selected = s.route == selectedDrawerRoute,
                            requester = requesters.getValue(s.route),
                            onClick = {
                                onNavigate(s.route)
                                onDrawerRoute(s.route)
                            }
                        ) { tint -> Icon(Icons.Default.Settings, contentDescription = s.label, tint = tint, modifier = Modifier.size(22.dp)) }
                    }
                    // Always there: it opens the profiles screen (switch, add, edit, kids profiles).
                    if (activeProfileName.isNotEmpty()) {
                        TopBarIcon(selected = false, requester = remember { FocusRequester() }, onClick = onSwitchProfile) { _ ->
                            val color = runCatching { Color(android.graphics.Color.parseColor(activeProfileColorHex)) }.getOrDefault(Color(0xFF1E88E5))
                            Box(Modifier.size(30.dp).clip(CircleShape).background(color), contentAlignment = Alignment.Center) {
                                if (!activeProfileAvatarImageUrl.isNullOrBlank()) {
                                    AsyncImage(model = activeProfileAvatarImageUrl, contentDescription = activeProfileName, modifier = Modifier.fillMaxSize())
                                } else {
                                    Text(activeProfileName.take(1).uppercase(), color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }
                }
                TopBarClock(Modifier.align(Alignment.CenterEnd).padding(end = 40.dp, top = 6.dp))
            }
        }
    }
}

@Composable
private fun TopBarItem(label: String, selected: Boolean, badge: Boolean, requester: FocusRequester, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val bg by animateColorAsState(
        when {
            focused -> Color.White
            selected -> Color.White.copy(alpha = 0.20f)
            else -> Color.Transparent
        }, tween(140), label = "topItemBg"
    )
    val fg = if (focused) Color.Black else if (selected) Color.White else Color.White.copy(alpha = 0.78f)
    Box(
        modifier = Modifier
            .focusRequester(requester)
            .onFocusChanged { focused = it.isFocused }
            .clip(RoundedCornerShape(50))
            .background(bg)
            .onPreviewKeyEvent { e ->
                if (e.type == KeyEventType.KeyUp && (e.key == Key.DirectionCenter || e.key == Key.Enter || e.key == Key.NumPadEnter)) {
                    onClick(); true
                } else e.key == Key.DirectionCenter || e.key == Key.Enter || e.key == Key.NumPadEnter
            }
            .focusable()
            .padding(horizontal = 22.dp, vertical = 9.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(label, color = fg, fontSize = 18.sp, fontWeight = if (selected || focused) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1)
        if (badge) Box(Modifier.align(Alignment.TopEnd).size(7.dp).clip(CircleShape).background(Color(0xFFE5484D)))
    }
}

@Composable
private fun TopBarIcon(selected: Boolean, requester: FocusRequester, onClick: () -> Unit, content: @Composable (Color) -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val bg by animateColorAsState(
        when {
            focused -> Color.White
            selected -> Color.White.copy(alpha = 0.20f)
            else -> Color.Transparent
        }, tween(140), label = "topIconBg"
    )
    Box(
        modifier = Modifier
            .focusRequester(requester)
            .onFocusChanged { focused = it.isFocused }
            .size(40.dp)
            .clip(CircleShape)
            .background(bg)
            .onPreviewKeyEvent { e ->
                if (e.type == KeyEventType.KeyUp && (e.key == Key.DirectionCenter || e.key == Key.Enter || e.key == Key.NumPadEnter)) {
                    onClick(); true
                } else e.key == Key.DirectionCenter || e.key == Key.Enter || e.key == Key.NumPadEnter
            }
            .focusable(),
        contentAlignment = Alignment.Center
    ) { content(if (focused) Color.Black else Color.White) }
}

@Composable
private fun TopBarClock(modifier: Modifier) {
    var now by remember { mutableStateOf(Date()) }
    LaunchedEffect(Unit) {
        while (true) {
            now = Date()
            delay(15_000L)
        }
    }
    Text(
        text = SimpleDateFormat("H:mm", Locale.getDefault()).format(now),
        color = Color.White,
        fontSize = 22.sp,
        fontWeight = FontWeight.Medium,
        modifier = modifier
    )
}

/**
 * A small glass switch (Movies / Shows) at the top of a collection folder. Moving onto an option
 * shows it, as on the top bar.
 */
@Composable
fun NachosTypeSwitch(options: List<Pair<String, String>>, selected: String?, onSelect: (String) -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(50))
            .background(Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.16f), Color.White.copy(alpha = 0.07f))))
            .border(1.dp, Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.38f), Color.White.copy(alpha = 0.06f))), RoundedCornerShape(50))
            .padding(horizontal = 5.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        options.forEach { (key, label) ->
            var focused by remember { mutableStateOf(false) }
            val isSelected = key == selected
            val bg by animateColorAsState(
                when {
                    focused -> Color.White
                    isSelected -> Color.White.copy(alpha = 0.22f)
                    else -> Color.Transparent
                }, tween(140), label = "typeSwitchBg"
            )
            Box(
                modifier = Modifier
                    .onFocusChanged {
                        focused = it.isFocused
                        if (it.isFocused) onSelect(key)
                    }
                    .clip(RoundedCornerShape(50))
                    .background(bg)
                    .focusable()
                    .padding(horizontal = 20.dp, vertical = 7.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    label,
                    color = if (focused) Color.Black else if (isSelected) Color.White else Color.White.copy(alpha = 0.75f),
                    fontSize = 16.sp,
                    fontWeight = if (isSelected || focused) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1
                )
            }
        }
    }
}
