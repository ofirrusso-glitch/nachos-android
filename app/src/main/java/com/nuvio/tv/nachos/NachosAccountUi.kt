@file:OptIn(ExperimentalTvMaterial3Api::class)

package com.nuvio.tv.nachos

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.ui.screens.account.InputField
import com.nuvio.tv.ui.screens.settings.SettingsActionRow
import com.nuvio.tv.ui.screens.settings.SettingsDetailHeader
import com.nuvio.tv.ui.screens.settings.SettingsDialogActionButton
import com.nuvio.tv.ui.screens.settings.SettingsGroupCard
import com.nuvio.tv.ui.theme.NuvioTheme
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@HiltViewModel
class NachosAccountViewModel @Inject constructor(
    val manager: NachosAccountManager
) : ViewModel()

@Composable
internal fun NachosAccountException.Reason.message(): String = when (this) {
    NachosAccountException.Reason.AUTH -> stringResource(R.string.nachos_error_auth)
    NachosAccountException.Reason.DISABLED -> stringResource(R.string.nachos_error_disabled)
    NachosAccountException.Reason.EXPIRED -> stringResource(R.string.nachos_error_expired)
    NachosAccountException.Reason.DEVICE_LIMIT -> stringResource(R.string.nachos_error_device_limit)
    NachosAccountException.Reason.DEVICE_REVOKED -> stringResource(R.string.nachos_error_device_revoked)
    NachosAccountException.Reason.NO_ACCOUNT -> stringResource(R.string.nachos_error_no_account)
    NachosAccountException.Reason.TOO_MANY_ATTEMPTS -> stringResource(R.string.nachos_error_too_many)
    NachosAccountException.Reason.SESSION_ENDED -> stringResource(R.string.nachos_error_session_ended)
    NachosAccountException.Reason.NOT_CONFIGURED -> stringResource(R.string.nachos_error_not_configured)
    NachosAccountException.Reason.UNREACHABLE -> stringResource(R.string.nachos_error_unreachable)
    NachosAccountException.Reason.MEDIA_SERVER,
    NachosAccountException.Reason.DEVICE_NOT_REGISTERED,
    NachosAccountException.Reason.FAILED -> stringResource(R.string.nachos_error_failed)
}

internal fun Throwable.nachosReason(): NachosAccountException.Reason =
    (this as? NachosAccountException)?.reason ?: NachosAccountException.Reason.FAILED

/** The first screen until the person signs in: a name and a password, nothing else. */
@Composable
fun NachosSignInScreen(
    manager: NachosAccountManager,
    turnedOff: NachosAccountState.TurnedOff? = null
) {
    val scope = rememberCoroutineScope()
    var username by remember { mutableStateOf(turnedOff?.userName.orEmpty()) }
    var password by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<NachosAccountException.Reason?>(null) }
    val canSignIn = !working && username.isNotBlank() && password.isNotEmpty()
    val signIn: () -> Unit = {
        if (canSignIn) {
            working = true
            error = null
            scope.launch {
                try {
                    manager.signIn(username, password)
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

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.linearGradient(listOf(Color(0xFF1C1238), NuvioTheme.colors.Background, Color(0xFF0F1A33)))),
        contentAlignment = Alignment.Center
    ) {
        androidx.compose.foundation.layout.Row(
            horizontalArrangement = Arrangement.spacedBy(32.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
        Column(
            modifier = Modifier
                .width(560.dp)
                .background(Color(0xCC161618), MaterialTheme.shapes.extraLarge)
                .padding(40.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Image(
                painter = painterResource(R.drawable.app_logo_wordmark),
                contentDescription = null,
                modifier = Modifier.height(56.dp)
            )
            Text(
                text = stringResource(R.string.nachos_signin_title),
                style = MaterialTheme.typography.headlineSmall,
                color = NuvioTheme.colors.TextPrimary
            )
            if (turnedOff != null) {
                Text(
                    text = turnedOff.reason.message(),
                    style = MaterialTheme.typography.bodyMedium,
                    color = NuvioTheme.colors.Warning
                )
            } else {
                Text(
                    text = stringResource(R.string.nachos_signin_subtitle),
                    style = MaterialTheme.typography.bodyMedium,
                    color = NuvioTheme.colors.TextSecondary
                )
            }
            LabeledField(stringResource(R.string.nachos_signin_username)) {
                InputField(
                    value = username,
                    onValueChange = { username = it },
                    placeholder = stringResource(R.string.nachos_signin_username),
                    keyboardType = KeyboardType.Email,
                    imeAction = ImeAction.Next,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            LabeledField(stringResource(R.string.nachos_signin_password)) {
                InputField(
                    value = password,
                    onValueChange = { password = it },
                    placeholder = stringResource(R.string.nachos_signin_password),
                    keyboardType = KeyboardType.Password,
                    isPassword = true,
                    imeAction = ImeAction.Done,
                    onImeAction = signIn,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            error?.let {
                Text(text = it.message(), style = MaterialTheme.typography.bodySmall, color = NuvioTheme.colors.Error)
            }
            SettingsDialogActionButton(
                text = stringResource(if (working) R.string.nachos_signin_working else R.string.nachos_signin_button),
                onClick = signIn,
                primary = true,
                enabled = canSignIn,
                modifier = Modifier.fillMaxWidth()
            )
        }
        NachosQrSignIn(manager)
        }
    }
}

/**
 * Nachos: sign in by scanning a QR code with a phone. The phone opens the owner's link page,
 * enters the name and password there, and this TV signs itself in (the password never comes here).
 */
@Composable
private fun NachosQrSignIn(manager: NachosAccountManager) {
    val page = remember { manager.linkPage() } ?: return
    var code by remember { mutableStateOf<NachosLinkCode?>(null) }
    var failed by remember { mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        while (true) {
            val fresh = runCatching { manager.startLink() }.getOrNull()
            if (fresh == null) {
                failed = true
                kotlinx.coroutines.delay(15_000L)
                continue
            }
            failed = false
            code = fresh
            val until = System.currentTimeMillis() + (fresh.expiresInSec - 20).coerceAtLeast(60) * 1000L
            while (System.currentTimeMillis() < until) {
                kotlinx.coroutines.delay(3_000L)
                val done = runCatching { manager.pollLink(fresh) }.getOrDefault(false)
                if (done) return@LaunchedEffect
            }
        }
    }
    val current = code
    Column(
        modifier = Modifier
            .width(360.dp)
            .background(Color(0xCC161618), MaterialTheme.shapes.extraLarge)
            .padding(32.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = stringResource(R.string.nachos_qr_title),
            style = MaterialTheme.typography.titleLarge,
            color = NuvioTheme.colors.TextPrimary
        )
        if (current != null) {
            val url = manager.linkUrl(current) ?: page
            val bitmap = remember(url) { com.nuvio.tv.core.qr.QrCodeGenerator.generate(url, 480, 2) }
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = null,
                modifier = Modifier.width(240.dp).height(240.dp)
            )
            Text(
                text = current.code.chunked(4).joinToString(" "),
                style = MaterialTheme.typography.headlineSmall,
                color = NuvioTheme.colors.TextPrimary
            )
        } else {
            Box(Modifier.width(240.dp).height(240.dp), contentAlignment = Alignment.Center) {
                Text(
                    text = stringResource(if (failed) R.string.nachos_qr_offline else R.string.nachos_signin_working),
                    color = NuvioTheme.colors.TextSecondary
                )
            }
        }
        Text(
            text = stringResource(R.string.nachos_qr_body),
            style = MaterialTheme.typography.bodySmall,
            color = NuvioTheme.colors.TextSecondary
        )
    }
}

@Composable
internal fun LabeledField(label: String, field: @Composable () -> Unit) {
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(text = label, style = MaterialTheme.typography.labelMedium, color = NuvioTheme.colors.TextSecondary)
        field()
    }
}

/** Settings → Nachos account: who is signed in, check for changes, sign out. */
@Composable
fun NachosAccountSettingsContent(initialFocusRequester: FocusRequester?) {
    val viewModel: NachosAccountViewModel = hiltViewModel()
    val manager = viewModel.manager
    val state by manager.state.collectAsState()
    val ready = state as? NachosAccountState.Ready ?: return
    val scope = rememberCoroutineScope()
    val account = ready.config?.account
    val name = account?.displayName?.ifBlank { null } ?: account?.username?.ifBlank { null } ?: ready.session.userName

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        SettingsDetailHeader(
            title = stringResource(R.string.nachos_account_title),
            subtitle = stringResource(R.string.nachos_account_signed_in_as, name)
        )
        if (ready.offline) {
            Text(
                text = stringResource(R.string.nachos_account_offline),
                style = MaterialTheme.typography.bodySmall,
                color = NuvioTheme.colors.Warning
            )
        }
        account?.expiresAt?.let { until ->
            Text(
                text = stringResource(R.string.nachos_account_until, until.take(10)),
                style = MaterialTheme.typography.bodySmall,
                color = NuvioTheme.colors.TextSecondary
            )
        }
        val sources by manager.sources.collectAsState()
        if (sources.isNotEmpty()) {
            // Nachos: people see what they're connected to, not where it comes from.
            SettingsGroupCard(title = stringResource(R.string.nachos_sources_title)) {
                val media = sources.filterNot { it.kind.startsWith("iptv") }
                val live = sources.filter { it.kind.startsWith("iptv") }
                if (media.isNotEmpty()) SimpleStatusLine(stringResource(R.string.nachos_simple_media), media)
                if (live.isNotEmpty()) SimpleStatusLine(stringResource(R.string.nachos_simple_live), live)
            }
        } else if (ready.config != null && ready.config.mediaServers.isEmpty() && ready.config.addons.isEmpty() && ready.config.iptv.isEmpty()) {
            Text(
                text = stringResource(R.string.nachos_sources_none),
                style = MaterialTheme.typography.bodyMedium,
                color = NuvioTheme.colors.Warning
            )
        }
        // Subtitles from the person's own Telegram account (when the owner turned it on).
        NachosTelegramSettings()
        SettingsGroupCard {
            SettingsActionRow(
                title = stringResource(R.string.nachos_account_refresh),
                subtitle = stringResource(R.string.nachos_account_refresh_subtitle),
                onClick = { manager.refreshNow() },
                modifier = initialFocusRequester?.let { Modifier.focusRequester(it) } ?: Modifier
            )
            // Signing out clears the TV, so it takes two presses (within 5 seconds).
            var signOutArmedAt by remember { mutableStateOf(0L) }
            SettingsActionRow(
                title = stringResource(R.string.nachos_account_sign_out),
                subtitle = stringResource(R.string.nachos_account_sign_out_subtitle),
                onClick = {
                    val now = System.currentTimeMillis()
                    if (now - signOutArmedAt <= 5_000L) scope.launch { manager.signOut() }
                    else signOutArmedAt = now
                }
            )
        }
        Text(
            text = stringResource(R.string.nachos_account_managed_note),
            style = MaterialTheme.typography.bodySmall,
            color = NuvioTheme.colors.TextSecondary
        )
    }
}

/** One line per kind of content: working when anything of that kind works, with a plain status. */
@Composable
private fun SimpleStatusLine(title: String, group: List<NachosSourceStatus>) {
    val working = group.any { it.state == NachosSourceStatus.State.WORKING }
    val allWorking = group.all { it.state == NachosSourceStatus.State.WORKING }
    val (text, color) = when {
        allWorking -> stringResource(R.string.nachos_source_working) to NuvioTheme.colors.Success
        working -> stringResource(R.string.nachos_simple_partly) to NuvioTheme.colors.Warning
        else -> stringResource(R.string.nachos_simple_problem) to NuvioTheme.colors.Error
    }
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Text(text = title, style = MaterialTheme.typography.bodyMedium, color = NuvioTheme.colors.TextPrimary)
        Text(text = text, style = MaterialTheme.typography.bodySmall, color = color)
    }
}

@Suppress("unused")
@Composable
private fun SourceStatusLine(source: NachosSourceStatus) {
    val kind = when (source.kind) {
        "jellyfin" -> "Jellyfin"
        "emby" -> "Emby"
        "stremio_addon" -> stringResource(R.string.nachos_kind_addon)
        "iptv_m3u", "iptv_xtream" -> "IPTV"
        else -> source.kind
    }
    val (text, color) = when (source.state) {
        NachosSourceStatus.State.WORKING -> stringResource(
            if (source.kind.startsWith("iptv")) R.string.nachos_source_iptv_ready else R.string.nachos_source_working
        ) to NuvioTheme.colors.Success
        NachosSourceStatus.State.WAITING_FOR_FEATURE -> stringResource(R.string.nachos_source_iptv_later) to NuvioTheme.colors.TextSecondary
        NachosSourceStatus.State.PROBLEM -> problemText(source.problem) to NuvioTheme.colors.Error
    }
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Text(
            text = "${source.name.ifBlank { kind }} · $kind",
            style = MaterialTheme.typography.bodyMedium,
            color = NuvioTheme.colors.TextPrimary
        )
        val iptv = source.kind.startsWith("iptv")
        val line = if (iptv && source.state == NachosSourceStatus.State.WORKING) {
            if (source.channelCount > 0) stringResource(R.string.nachos_source_iptv_channels, source.channelCount)
            else stringResource(R.string.nachos_source_iptv_loading)
        } else text
        Text(text = line, style = MaterialTheme.typography.bodySmall, color = color)
        if (iptv && !source.guideProblem.isNullOrBlank()) {
            Text(
                text = stringResource(R.string.nachos_source_iptv_guide_problem, source.guideProblem),
                style = MaterialTheme.typography.bodySmall,
                color = NuvioTheme.colors.Error
            )
        }
    }
}

@Composable
private fun problemText(code: String?): String = when (code) {
    "server_unreachable" -> stringResource(R.string.nachos_problem_unreachable)
    "server_login_rejected" -> stringResource(R.string.nachos_problem_login_rejected)
    "no_server_login" -> stringResource(R.string.nachos_problem_no_login)
    "server_redirects" -> stringResource(R.string.nachos_problem_redirects)
    "device_unreachable", "device_not_found" -> stringResource(R.string.nachos_problem_device_unreachable)
    "device_auth_required" -> stringResource(R.string.nachos_problem_login_rejected)
    "no_addon_url" -> stringResource(R.string.nachos_problem_no_addon_url)
    "iptv_error" -> stringResource(R.string.nachos_problem_iptv_error)
    "iptv_add_failed" -> stringResource(R.string.nachos_problem_iptv_add_failed)
    else -> stringResource(R.string.nachos_problem_other, code ?: "?")
}
