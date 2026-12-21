package com.nuvio.tv.nachos

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.ui.screens.account.InputField
import com.nuvio.tv.ui.screens.settings.SettingsActionRow
import com.nuvio.tv.ui.screens.settings.SettingsGroupCard
import com.nuvio.tv.ui.theme.NuvioTheme

/**
 * Settings → Nachos account → Telegram: sign in with the person's own Telegram account (QR code
 * scanned in the Telegram app; the cloud password, if the account has one, typed here), so
 * subtitles from Telegram channels show up next to the others. Hidden until the owner adds the
 * Telegram app id in the dashboard.
 */
@Composable
internal fun NachosTelegramSettings() {
    val context = LocalContext.current
    val telegram = remember {
        runCatching {
            dagger.hilt.android.EntryPointAccessors.fromApplication(context.applicationContext, NachosTelegramEntryPoint::class.java).nachosTelegram()
        }.getOrNull()
    } ?: return
    androidx.compose.runtime.LaunchedEffect(Unit) { telegram.resumeIfSignedIn() }
    val state by telegram.state.collectAsState()
    if (state is NachosTelegram.State.NotConfigured) return
    var signOutArmedAt by remember { mutableStateOf(0L) }

    SettingsGroupCard(title = stringResource(R.string.nachos_telegram_title), subtitle = stringResource(R.string.nachos_telegram_subtitle)) {
        when (val s = state) {
            is NachosTelegram.State.Ready -> SettingsActionRow(
                title = stringResource(R.string.nachos_telegram_signed_in, s.name.ifBlank { "Telegram" }),
                subtitle = stringResource(R.string.nachos_telegram_sign_out_hint),
                onClick = {
                    val now = System.currentTimeMillis()
                    if (now - signOutArmedAt <= 5_000L) telegram.signOut() else signOutArmedAt = now
                }
            )
            is NachosTelegram.State.WaitQr -> {
                TelegramQr(s.link)
                SettingsActionRow(
                    title = stringResource(R.string.nachos_telegram_cancel),
                    subtitle = null,
                    onClick = { telegram.cancelSignIn() }
                )
            }
            is NachosTelegram.State.WaitPassword -> {
                var password by remember { mutableStateOf("") }
                Text(
                    text = stringResource(if (s.wrong) R.string.nachos_telegram_password_wrong else R.string.nachos_telegram_password, s.hint),
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (s.wrong) NuvioTheme.colors.Warning else NuvioTheme.colors.TextSecondary
                )
                InputField(
                    value = password,
                    onValueChange = { password = it },
                    placeholder = stringResource(R.string.nachos_telegram_password_field),
                    isPassword = true,
                    imeAction = ImeAction.Done,
                    onImeAction = { if (password.isNotEmpty()) telegram.sendPassword(password) },
                    modifier = Modifier.fillMaxWidth()
                )
                SettingsActionRow(
                    title = stringResource(R.string.nachos_telegram_password_send),
                    subtitle = null,
                    onClick = { if (password.isNotEmpty()) telegram.sendPassword(password) }
                )
            }
            NachosTelegram.State.Starting -> Text(
                text = stringResource(R.string.nachos_signin_working),
                style = MaterialTheme.typography.bodyMedium,
                color = NuvioTheme.colors.TextSecondary
            )
            is NachosTelegram.State.Failed -> SettingsActionRow(
                title = stringResource(R.string.nachos_telegram_sign_in),
                subtitle = stringResource(
                    when (s.reason) {
                        "unsupported" -> R.string.nachos_telegram_unsupported
                        "unavailable" -> R.string.nachos_telegram_unavailable
                        else -> R.string.nachos_telegram_failed
                    }
                ),
                onClick = { telegram.startSignIn() }
            )
            else -> SettingsActionRow(
                title = stringResource(R.string.nachos_telegram_sign_in),
                subtitle = stringResource(R.string.nachos_telegram_sign_in_hint),
                onClick = { telegram.startSignIn() }
            )
        }
    }
}

@Composable
private fun TelegramQr(link: String) {
    val bitmap = remember(link) { com.nuvio.tv.core.qr.QrCodeGenerator.generate(link, 480, 2) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = null,
            modifier = Modifier
                .width(220.dp)
                .height(220.dp)
                .background(Color.White, MaterialTheme.shapes.medium)
                .padding(8.dp)
        )
        Text(
            text = stringResource(R.string.nachos_telegram_qr_body),
            style = MaterialTheme.typography.bodySmall,
            color = NuvioTheme.colors.TextSecondary
        )
    }
}
