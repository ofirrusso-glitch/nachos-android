package com.nuvio.tv.nachos

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.ui.theme.NuvioTheme
import dagger.hilt.android.EntryPointAccessors

/** TheTVDB's name and address under a title whose texts it added. */
@Composable
fun NachosTvdbCredit(metaId: String) {
    val context = LocalContext.current
    val used = remember(metaId) {
        runCatching { EntryPointAccessors.fromApplication(context.applicationContext, NachosTvdbEntryPoint::class.java).nachosTvdb().used(metaId) }.getOrDefault(false)
    }
    if (used) Text(
        text = stringResource(R.string.nachos_tvdb_credit),
        style = androidx.tv.material3.MaterialTheme.typography.labelSmall,
        color = NuvioTheme.colors.TextSecondary
    )
}
