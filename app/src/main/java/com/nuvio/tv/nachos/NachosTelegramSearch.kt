package com.nuvio.tv.nachos

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Button
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Text
import com.nuvio.tv.R
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Search in the shared Telegram channels by the text sent with each video, and the "Hebrew dubbed only" list.
 * Draws nothing without StreamGram or in a kids profile. A dubbed list once seen is kept (text only, no links).
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun NachosTelegramSearch(query: String, onPlay: (url: String, title: String) -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext
    val addons = remember { EntryPointAccessors.fromApplication(app, NachosDubEntryPoint::class.java).addonRepository() }
    val kids = remember { EntryPointAccessors.fromApplication(app, NachosKidsEntryPoint::class.java).nachosKids() }
    var base by remember { mutableStateOf<String?>(null) }
    var dubbedOnly by rememberSaveable { mutableStateOf(false) }
    var found by remember { mutableStateOf(emptyList<Pair<String, String>>()) }

    LaunchedEffect(Unit) {
        base = if (kids.active.value) null
        else addons.getInstalledAddons().first().firstOrNull { it.enabled && NachosStreamGram.isStreamGram(it) }?.baseUrl
    }
    val address = base ?: return
    val words = query.trim()

    LaunchedEffect(address, words, dubbedOnly) {
        found = emptyList()
        if (!dubbedOnly && words.length < 2) return@LaunchedEffect
        delay(350)
        val all = withContext(Dispatchers.IO) { ask(address, if (dubbedOnly) "dubbed" else words) } ?: return@LaunchedEffect
        val wanted = words.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        found = all.filter { (text, _) -> wanted.all { text.lowercase().contains(it) } }
    }

    androidx.compose.foundation.layout.Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { dubbedOnly = !dubbedOnly }, modifier = Modifier) {
            Text((if (dubbedOnly) "\u2713 " else "") + stringResource(R.string.nachos_dubbed_only))
        }
        if (found.isNotEmpty()) {
            Text(stringResource(R.string.nachos_telegram_results))
            LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(vertical = 4.dp)) {
                items(found, key = { it.second }) { (text, url) ->
                    Button(onClick = { onPlay(url, text) }) { Text(text, maxLines = 2) }
                }
            }
        }
    }
}

/** (text, address) of each video; null when StreamGram didn't answer. Addresses hold the token: never logged. */
private fun ask(base: String, query: String): List<Pair<String, String>>? = runCatching {
    val q = java.net.URLEncoder.encode(query.replace('/', ' '), "UTF-8").replace("+", "%20")
    val connection = java.net.URL("${base.trimEnd('/')}/nachos/search/$q.json").openConnection() as java.net.HttpURLConnection
    connection.connectTimeout = 10_000
    connection.readTimeout = 30_000
    val streams = try {
        JSONObject(connection.inputStream.bufferedReader().use { it.readText() }).getJSONArray("streams")
    } finally {
        connection.disconnect()
    }
    (0 until streams.length()).mapNotNull { index ->
        val stream = streams.getJSONObject(index)
        val url = stream.optString("url")
        val text = stream.optString("nachosText").ifBlank { stream.optString("title") }
        if (url.isBlank() || text.isBlank()) null else text to url
    }.distinctBy { it.second }
}.getOrNull()
