@file:OptIn(ExperimentalTvMaterial3Api::class)

package com.nuvio.tv.nachos

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.ui.theme.NuvioTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** What the phone sign-in shows: hidden when the owner has no link page. */
internal sealed interface NachosPhoneSignIn {
    data object Hidden : NachosPhoneSignIn
    data object Loading : NachosPhoneSignIn
    data object Offline : NachosPhoneSignIn
    data class Ready(val qr: ImageBitmap, val code: String) : NachosPhoneSignIn
}

/** The first screen until the person signs in: with the remote, or by scanning with a phone. */
@Composable
fun NachosSignInScreen(
    manager: NachosAccountManager,
    turnedOff: NachosAccountState.TurnedOff? = null
) {
    val scope = rememberCoroutineScope()
    var username by rememberSaveable { mutableStateOf(turnedOff?.userName.orEmpty()) }
    // Never saved with the screen's state: it only lives while the screen does.
    var password by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<NachosAccountException.Reason?>(null) }

    NachosSignInContent(
        username = username,
        onUsername = { username = it; error = null },
        password = password,
        onPassword = { password = it; error = null },
        working = working,
        error = error?.message(),
        notice = turnedOff?.reason?.message(),
        phone = rememberPhoneSignIn(manager) { reason -> error = reason },
        onSignIn = {
            if (!working && username.isNotBlank() && password.isNotEmpty()) {
                working = true
                error = null
                scope.launch {
                    try {
                        manager.signIn(username.trim(), password)
                        password = ""
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (failure: Throwable) {
                        error = failure.nachosReason()
                    } finally {
                        working = false
                    }
                }
            }
        }
    )
}

/**
 * Sign in by scanning a QR code: the phone opens the owner's link page, the name and password are
 * entered there, and this TV signs itself in (the password never comes here).
 */
@Composable
private fun rememberPhoneSignIn(manager: NachosAccountManager, onProblem: (NachosAccountException.Reason?) -> Unit): NachosPhoneSignIn {
    val page = remember { manager.linkPage() } ?: return NachosPhoneSignIn.Hidden
    var state by remember { mutableStateOf<NachosPhoneSignIn>(NachosPhoneSignIn.Loading) }
    LaunchedEffect(Unit) {
        while (true) {
            val fresh = try {
                manager.startLink()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Throwable) {
                null
            }
            if (fresh == null) {
                state = NachosPhoneSignIn.Offline
                delay(15_000L)
                continue
            }
            val url = manager.linkUrl(fresh) ?: page
            state = NachosPhoneSignIn.Ready(
                qr = com.nuvio.tv.core.qr.QrCodeGenerator.generate(url, 480, 0).asImageBitmap(),
                code = fresh.code.chunked(4).joinToString(" ")
            )
            // Not the clock of the day: a TV that sets it right after starting would keep a code too long.
            // A new code comes well before the old one ends, so nobody types one that is about to.
            val until = android.os.SystemClock.elapsedRealtime() + (fresh.expiresInSec - 60).coerceAtLeast(60) * 1000L
            while (android.os.SystemClock.elapsedRealtime() < until) {
                delay(3_000L)
                val next = try {
                    if (manager.pollLink(fresh)) return@LaunchedEffect
                    NachosLinkRules.Next.KEEP
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (failure: Throwable) {
                    NachosLinkRules.after(failure).also {
                        if (it == NachosLinkRules.Next.NEW_CODE_AND_SAY) onProblem(failure.nachosReason())
                    }
                }
                if (next != NachosLinkRules.Next.KEEP) break
            }
        }
    }
    return state
}

private val BrandPurple = Color(0xFF4A1C9E)
private val BrandBlue = Color(0xFF2C7BE0)
private val FieldShape = RoundedCornerShape(14.dp)

@Composable
internal fun NachosSignInContent(
    username: String,
    onUsername: (String) -> Unit,
    password: String,
    onPassword: (String) -> Unit,
    working: Boolean,
    error: String?,
    notice: String?,
    phone: NachosPhoneSignIn,
    onSignIn: () -> Unit
) {
    val nameFocus = remember { FocusRequester() }
    val passwordFocus = remember { FocusRequester() }
    val buttonFocus = remember { FocusRequester() }
    // The remote starts where something is missing.
    LaunchedEffect(Unit) {
        withFrameNanos { }
        runCatching { (if (username.isBlank()) nameFocus else passwordFocus).requestFocus() }
    }
    // A wrong password: straight back to it.
    LaunchedEffect(error) {
        if (error != null) runCatching { passwordFocus.requestFocus() }
    }

    val form: @Composable (Modifier) -> Unit = { modifier ->
        Column(modifier = modifier) {
            Image(
                painter = painterResource(R.drawable.app_logo_wordmark),
                contentDescription = "Nachos",
                contentScale = ContentScale.Fit,
                modifier = Modifier.height(44.dp)
            )
            Spacer(Modifier.height(28.dp))
            Text(
                text = stringResource(R.string.nachos_signin_title),
                style = MaterialTheme.typography.headlineLarge,
                fontWeight = FontWeight.SemiBold,
                color = Color.White
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = notice ?: stringResource(R.string.nachos_signin_subtitle),
                style = MaterialTheme.typography.bodyMedium,
                color = if (notice != null) NuvioTheme.colors.Warning else Color.White.copy(alpha = 0.66f)
            )
            Spacer(Modifier.height(24.dp))
            SignInField(
                value = username,
                onValueChange = onUsername,
                label = stringResource(R.string.nachos_signin_username),
                enabled = !working,
                keyboardType = KeyboardType.Email,
                imeAction = ImeAction.Next,
                onImeAction = { runCatching { passwordFocus.requestFocus() } },
                modifier = Modifier.fillMaxWidth().focusRequester(nameFocus)
            )
            Spacer(Modifier.height(12.dp))
            SignInField(
                value = password,
                onValueChange = onPassword,
                label = stringResource(R.string.nachos_signin_password),
                enabled = !working,
                isPassword = true,
                keyboardType = KeyboardType.Password,
                imeAction = ImeAction.Done,
                onImeAction = {
                    if (username.isBlank()) runCatching { nameFocus.requestFocus() }
                    else {
                        runCatching { buttonFocus.requestFocus() }
                        onSignIn()
                    }
                },
                modifier = Modifier.fillMaxWidth().focusRequester(passwordFocus)
            )
            AnimatedVisibility(
                visible = error != null,
                enter = fadeIn(tween(160)) + expandVertically(tween(160)),
                exit = fadeOut(tween(120)) + shrinkVertically(tween(120))
            ) {
                Text(
                    text = error.orEmpty(),
                    style = MaterialTheme.typography.bodyMedium,
                    color = NuvioTheme.colors.Error,
                    modifier = Modifier.padding(top = 12.dp).semantics { liveRegion = LiveRegionMode.Polite }
                )
            }
            Spacer(Modifier.height(20.dp))
            SignInButton(
                working = working,
                onClick = {
                    // Something still empty: the press goes there instead of doing nothing.
                    when {
                        username.isBlank() -> runCatching { nameFocus.requestFocus() }
                        password.isEmpty() -> runCatching { passwordFocus.requestFocus() }
                        else -> onSignIn()
                    }
                },
                modifier = Modifier.fillMaxWidth().focusRequester(buttonFocus)
            )
        }
    }

    BoxWithConstraints(
        modifier = Modifier.fillMaxSize().background(NuvioTheme.colors.Background),
        contentAlignment = Alignment.Center
    ) {
        SignInBackdrop()
        // A TV (or a tablet on its side) shows both ways next to each other; a narrow touch screen
        // shows the form, then the code under it.
        if (maxWidth >= 840.dp) {
            Row(
                modifier = Modifier.padding(horizontal = 58.dp),
                horizontalArrangement = Arrangement.spacedBy(72.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                form(Modifier.width(400.dp))
                if (phone != NachosPhoneSignIn.Hidden) {
                    Box(Modifier.width(1.dp).height(300.dp).background(verticalFade()))
                    PhoneSignIn(phone, Modifier.width(280.dp))
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .imePadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = 40.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(44.dp, Alignment.CenterVertically)
            ) {
                form(Modifier.widthIn(max = 460.dp).fillMaxWidth())
                if (phone != NachosPhoneSignIn.Hidden) PhoneSignIn(phone, Modifier.widthIn(max = 460.dp))
            }
        }
    }
}

private fun verticalFade() = Brush.verticalGradient(
    listOf(Color.Transparent, Color.White.copy(alpha = 0.18f), Color.Transparent)
)

/** The logo's own colours as two soft lights, and its shape, large and barely there. */
@Composable
private fun SignInBackdrop() {
    Box(Modifier.fillMaxSize()) {
        Canvas(Modifier.fillMaxSize()) {
            drawRect(Brush.radialGradient(
                listOf(BrandPurple.copy(alpha = 0.55f), Color.Transparent),
                center = Offset(size.width * 0.08f, size.height * 1.05f), radius = size.width * 0.62f
            ))
            drawRect(Brush.radialGradient(
                listOf(BrandBlue.copy(alpha = 0.30f), Color.Transparent),
                center = Offset(size.width * 0.98f, -size.height * 0.10f), radius = size.width * 0.55f
            ))
            val side = size.height * 1.15f
            val left = size.width * 0.64f
            val top = (size.height - side) / 2f
            val mark = Path().apply {
                moveTo(left, top)
                lineTo(left + side * 0.95f, top + side / 2f)
                lineTo(left, top + side)
                close()
            }
            // Fades in from its flat side: a hard edge there would cut through the form.
            drawPath(mark, Brush.horizontalGradient(
                listOf(Color.Transparent, BrandBlue.copy(alpha = 0.14f)), startX = left, endX = left + side * 0.6f
            ))
        }
    }
}

@Composable
private fun PhoneSignIn(state: NachosPhoneSignIn, modifier: Modifier = Modifier) {
    Column(modifier = modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Crossfade(targetState = state, animationSpec = tween(220), label = "qr") { shown ->
            Box(
                modifier = Modifier
                    .size(212.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .background(if (shown is NachosPhoneSignIn.Ready) Color.White else Color.White.copy(alpha = 0.06f)),
                contentAlignment = Alignment.Center
            ) {
                when (shown) {
                    is NachosPhoneSignIn.Ready -> Image(
                        bitmap = shown.qr,
                        contentDescription = stringResource(R.string.nachos_qr_title),
                        modifier = Modifier.size(176.dp)
                    )
                    NachosPhoneSignIn.Offline -> Text(
                        text = stringResource(R.string.nachos_qr_offline),
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.White.copy(alpha = 0.66f),
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(20.dp)
                    )
                    else -> CircularProgressIndicator(
                        color = Color.White.copy(alpha = 0.7f), strokeWidth = 2.5.dp, modifier = Modifier.size(28.dp)
                    )
                }
            }
        }
        Spacer(Modifier.height(20.dp))
        Text(
            text = stringResource(R.string.nachos_qr_title),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = Color.White,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = stringResource(R.string.nachos_qr_body),
            style = MaterialTheme.typography.bodySmall,
            color = Color.White.copy(alpha = 0.66f),
            textAlign = TextAlign.Center
        )
        if (state is NachosPhoneSignIn.Ready) {
            Spacer(Modifier.height(12.dp))
            Text(
                text = state.code,
                style = MaterialTheme.typography.titleMedium.copy(textDirection = TextDirection.Ltr),
                color = Color.White.copy(alpha = 0.9f)
            )
        }
    }
}

/** Focus the Google TV way: the focused control lights up; the keyboard only opens on a press. */
@Composable
private fun SignInField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    enabled: Boolean,
    keyboardType: KeyboardType,
    imeAction: ImeAction,
    onImeAction: () -> Unit,
    modifier: Modifier = Modifier,
    isPassword: Boolean = false
) {
    val textFocus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    var editing by remember { mutableStateOf(false) }
    LaunchedEffect(editing) {
        if (editing) {
            textFocus.requestFocus()
            keyboard?.show()
        }
    }
    fun done() {
        editing = false
        keyboard?.hide()
        onImeAction()
    }
    Surface(
        onClick = { editing = true },
        enabled = enabled,
        modifier = modifier.semantics { contentDescription = label },
        shape = ClickableSurfaceDefaults.shape(FieldShape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = Color.White.copy(alpha = 0.08f),
            contentColor = Color.White,
            focusedContainerColor = Color.White.copy(alpha = 0.16f),
            focusedContentColor = Color.White,
            pressedContainerColor = Color.White.copy(alpha = 0.20f),
            pressedContentColor = Color.White,
            disabledContainerColor = Color.White.copy(alpha = 0.05f),
            disabledContentColor = Color.White.copy(alpha = 0.5f)
        ),
        border = ClickableSurfaceDefaults.border(
            border = Border(BorderStroke(1.dp, Color.White.copy(alpha = 0.10f)), shape = FieldShape),
            focusedBorder = Border(BorderStroke(2.dp, Color.White), shape = FieldShape)
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1f, pressedScale = 0.99f)
    ) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            enabled = enabled,
            singleLine = true,
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.None,
                autoCorrectEnabled = false,
                keyboardType = keyboardType,
                imeAction = imeAction
            ),
            keyboardActions = KeyboardActions(onDone = { done() }, onNext = { done() }),
            textStyle = MaterialTheme.typography.bodyLarge.copy(
                color = if (enabled) Color.White else Color.White.copy(alpha = 0.5f),
                textDirection = TextDirection.Content,
                // A name in English still starts where the Hebrew form does.
                textAlign = if (LocalLayoutDirection.current == LayoutDirection.Rtl) TextAlign.Right else TextAlign.Left
            ),
            cursorBrush = SolidColor(if (editing) Color.White else Color.Transparent),
            visualTransformation = if (isPassword) PasswordVisualTransformation() else VisualTransformation.None,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 16.dp)
                .focusRequester(textFocus)
                .onFocusChanged {
                    if (!it.isFocused && editing) {
                        editing = false
                        keyboard?.hide()
                    }
                },
            decorationBox = { text ->
                if (value.isEmpty()) {
                    Text(text = label, style = MaterialTheme.typography.bodyLarge, color = Color.White.copy(alpha = 0.55f))
                }
                text()
            }
        )
    }
}

@Composable
private fun SignInButton(working: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Surface(
        onClick = { if (!working) onClick() },
        modifier = modifier,
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(50)),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = BrandBlue,
            contentColor = Color.White,
            focusedContainerColor = Color.White,
            focusedContentColor = Color(0xFF101014),
            pressedContainerColor = Color.White.copy(alpha = 0.88f),
            pressedContentColor = Color(0xFF101014)
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.03f, pressedScale = 0.98f)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().height(52.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (working) {
                CircularProgressIndicator(
                    color = androidx.tv.material3.LocalContentColor.current,
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(18.dp)
                )
            }
            Text(
                text = stringResource(if (working) R.string.nachos_signin_working else R.string.nachos_signin_button),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}
