package com.nuvio.tv.nachos

import android.content.Context
import android.util.Log
import com.nuvio.tv.domain.model.Subtitle
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipInputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.drinkless.tdlib.Client
import org.drinkless.tdlib.TdApi

/**
 * Nachos: subtitles from Telegram, straight from the TV with the person's own Telegram account
 * (no server in between). It uses TDLib, Telegram's official client library, built from source in
 * the app's build. Signing in is with a QR code scanned in the Telegram app on the phone (and the
 * account's cloud password when it has one); the session stays on this TV only.
 *
 * Search: the subtitle channels the owner lists in the dashboard (public channels, read without
 * joining) and every chat the account is in, for subtitle files (.srt, .ass, .vtt, or a .zip of
 * them) named after the title. The best few are downloaded, unpacked, turned into UTF-8 and offered
 * next to the other subtitle sources as "Telegram".
 */
@Singleton
class NachosTelegram @Inject constructor(
    @ApplicationContext private val context: Context
) {
    sealed interface State {
        /** No Telegram app id in the dashboard yet. */
        object NotConfigured : State
        object SignedOut : State
        object Starting : State
        /** Scan [link] (tg://login?token=…) with the Telegram app: Settings → Devices → Link Desktop Device. */
        data class WaitQr(val link: String) : State
        /** The account has a cloud password ("two-step verification"). */
        data class WaitPassword(val hint: String, val wrong: Boolean = false) : State
        data class Ready(val name: String) : State
        /** A sign-in step this TV can't do (e.g. the phone number has no Telegram account). */
        data class Failed(val reason: String) : State
    }

    class TelegramException(val code: Int, message: String) : Exception(message)

    private val prefs = context.getSharedPreferences("nachos_telegram", Context.MODE_PRIVATE)
    private val mutableState = MutableStateFlow<State>(if (configured()) State.SignedOut else State.NotConfigured)
    val state: StateFlow<State> = mutableState.asStateFlow()

    @Volatile private var client: Client? = null
    /** True while the person asked to sign in (QR shown); otherwise a signed-out client just waits. */
    @Volatile private var wantSignIn = false
    private val chatIds = ConcurrentHashMap<String, Long>()
    private val titles = ConcurrentHashMap<String, TitleInfo>()

    private fun configured() = NachosKeys.telegramApiId > 0 && NachosKeys.telegramApiHash.isNotBlank()

    /** Signed in on this TV before (so searching may start the client by itself). */
    val signedInBefore: Boolean get() = prefs.getBoolean(KEY_SIGNED_IN, false)

    // ───────────── sign-in ─────────────

    /** Shows the QR code (Settings → Telegram). */
    fun startSignIn() {
        if (!configured()) { mutableState.value = State.NotConfigured; return }
        wantSignIn = true
        val c = client
        if (c == null) start() else c.send(TdApi.GetAuthorizationState()) { onAuthorization(it) }
    }

    fun cancelSignIn() {
        wantSignIn = false
        if (mutableState.value is State.WaitQr || mutableState.value is State.WaitPassword) mutableState.value = State.SignedOut
    }

    fun sendPassword(password: String) {
        val c = client ?: return
        c.send(TdApi.CheckAuthenticationPassword().apply { this.password = password }) { result ->
            if (result is TdApi.Error) {
                val hint = (mutableState.value as? State.WaitPassword)?.hint.orEmpty()
                mutableState.value = State.WaitPassword(hint, wrong = true)
            }
        }
    }

    fun signOut() {
        wantSignIn = false
        prefs.edit().putBoolean(KEY_SIGNED_IN, false).apply()
        val c = client
        if (c == null) { mutableState.value = if (configured()) State.SignedOut else State.NotConfigured; return }
        c.send(TdApi.LogOut()) { }
    }

    /** Starts the client when this TV signed in before (so the subtitle search can use it). */
    fun resumeIfSignedIn() {
        if (client == null && configured() && signedInBefore) start()
    }

    @Synchronized
    private fun start() {
        if (client != null) return
        mutableState.value = State.Starting
        runCatching { Client.execute(TdApi.SetLogVerbosityLevel().apply { newVerbosityLevel = 1 }) }
        client = try {
            Client.create({ update -> onUpdate(update) }, null, null)
        } catch (e: Throwable) {
            // The native library is missing (a build without TDLib) or can't load on this device.
            Log.w(TAG, "Telegram client unavailable: ${e.javaClass.simpleName}")
            mutableState.value = State.Failed("unavailable")
            null
        }
    }

    private fun onUpdate(update: TdApi.Object) {
        if (update is TdApi.UpdateAuthorizationState) onAuthorization(update.authorizationState)
    }

    private fun onAuthorization(state: TdApi.Object) {
        val c = client ?: return
        when (state) {
            is TdApi.AuthorizationStateWaitTdlibParameters -> {
                val dir = File(context.filesDir, "telegram").apply { mkdirs() }
                c.send(TdApi.SetTdlibParameters().apply {
                    useTestDc = false
                    databaseDirectory = dir.absolutePath
                    filesDirectory = File(context.cacheDir, "telegram-files").absolutePath
                    databaseEncryptionKey = ByteArray(0)
                    useFileDatabase = true
                    useChatInfoDatabase = true
                    useMessageDatabase = true
                    useSecretChats = false
                    apiId = NachosKeys.telegramApiId
                    apiHash = NachosKeys.telegramApiHash
                    systemLanguageCode = if (nachosAppLanguage() == "he") "he" else "en"
                    deviceModel = (android.os.Build.MODEL ?: "").ifBlank { "Android TV" }
                    systemVersion = "Android ${android.os.Build.VERSION.RELEASE}"
                    applicationVersion = "Nachos ${com.nuvio.tv.BuildConfig.VERSION_NAME}"
                }) { result ->
                    if (result is TdApi.Error) mutableState.value = State.Failed(result.message)
                }
            }
            is TdApi.AuthorizationStateWaitPhoneNumber -> {
                if (wantSignIn) {
                    c.send(TdApi.RequestQrCodeAuthentication().apply { otherUserIds = LongArray(0) }) { result ->
                        if (result is TdApi.Error) mutableState.value = State.Failed(result.message)
                    }
                } else {
                    prefs.edit().putBoolean(KEY_SIGNED_IN, false).apply()
                    mutableState.value = State.SignedOut
                }
            }
            is TdApi.AuthorizationStateWaitOtherDeviceConfirmation -> mutableState.value = State.WaitQr(state.link)
            is TdApi.AuthorizationStateWaitPassword -> mutableState.value = State.WaitPassword(state.passwordHint.orEmpty())
            is TdApi.AuthorizationStateReady -> {
                wantSignIn = false
                prefs.edit().putBoolean(KEY_SIGNED_IN, true).apply()
                mutableState.value = State.Ready("")
                c.send(TdApi.GetMe()) { me ->
                    if (me is TdApi.User) {
                        val name = listOf(me.firstName, me.lastName).filter { !it.isNullOrBlank() }.joinToString(" ")
                        mutableState.value = State.Ready(name)
                    }
                }
            }
            is TdApi.AuthorizationStateLoggingOut, is TdApi.AuthorizationStateClosing -> mutableState.value = State.Starting
            is TdApi.AuthorizationStateClosed -> {
                client = null
                chatIds.clear()
                if (wantSignIn) start() else mutableState.value = if (configured()) State.SignedOut else State.NotConfigured
            }
            // Signing in by phone code, e-mail or a new registration isn't offered on the TV.
            is TdApi.AuthorizationStateWaitCode, is TdApi.AuthorizationStateWaitEmailAddress,
            is TdApi.AuthorizationStateWaitEmailCode, is TdApi.AuthorizationStateWaitRegistration,
            is TdApi.AuthorizationStateWaitPremiumPurchase -> mutableState.value = State.Failed("unsupported")
            else -> Unit
        }
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun <T : TdApi.Object> call(function: TdApi.Function<T>): T = suspendCancellableCoroutine { cont ->
        val c = client
        if (c == null) {
            cont.resumeWithException(TelegramException(0, "not started"))
            return@suspendCancellableCoroutine
        }
        c.send(function) { result ->
            if (!cont.isActive) return@send
            if (result is TdApi.Error) cont.resumeWithException(TelegramException(result.code, result.message))
            else cont.resume(result as T)
        }
    }

    // ───────────── subtitles ─────────────

    private data class TitleInfo(val english: String, val hebrew: String?, val year: Int?)

    private data class Candidate(val chatId: Long, val messageId: Long, val fileId: Int, val name: String, val size: Long)

    /** Subtitles for a movie or episode, best match for the video file first. Empty when not signed in. */
    suspend fun searchSubtitles(imdbId: String, season: Int?, episode: Int?, filename: String?): List<Subtitle> =
        withContext(Dispatchers.IO) {
            if (!configured() || !signedInBefore) return@withContext emptyList()
            resumeIfSignedIn()
            val ready = withTimeoutOrNull(READY_WAIT_MS) { state.first { it is State.Ready || it is State.SignedOut || it is State.Failed } }
            if (ready !is State.Ready) return@withContext emptyList()
            cleanOldFiles()
            val info = titleInfo(imdbId) ?: titleFromFilename(filename) ?: return@withContext emptyList()
            val queries = buildQueries(info, season, episode)
            val found = LinkedHashMap<String, Candidate>()
            fun take(messages: Array<TdApi.Message>?) {
                messages?.forEach { m ->
                    val doc = (m.content as? TdApi.MessageDocument)?.document ?: return@forEach
                    val name = doc.fileName.orEmpty()
                    val file = doc.document ?: return@forEach
                    val size = maxOf(file.size, file.expectedSize)
                    if (subtitleExt(name) == null || size > MAX_FILE_BYTES) return@forEach
                    found.putIfAbsent("${m.chatId}:${m.id}", Candidate(m.chatId, m.id, file.id, name, size))
                }
            }
            for (username in NachosKeys.telegramChannels) {
                val chatId = chatIdOf(username) ?: continue
                for (q in queries) {
                    val r = runCatching {
                        call(TdApi.SearchChatMessages().apply {
                            this.chatId = chatId
                            topicId = null
                            query = q
                            senderId = null
                            fromMessageId = 0
                            offset = 0
                            limit = SEARCH_LIMIT
                            filter = TdApi.SearchMessagesFilterDocument()
                        })
                    }.getOrNull()
                    take(r?.messages)
                }
            }
            // The chats the account is in (joined subtitle channels and groups).
            for (q in queries) {
                val r = runCatching {
                    call(TdApi.SearchMessages().apply {
                        chatList = null
                        query = q
                        offset = ""
                        limit = SEARCH_LIMIT
                        filter = TdApi.SearchMessagesFilterDocument()
                        chatTypeFilter = null
                        minDate = 0
                        maxDate = 0
                    })
                }.getOrNull()
                take(r?.messages)
            }
            val ranked = found.values
                .filter { relevant(it.name, info, season, episode) }
                .sortedByDescending { score(it.name, info, filename, season, episode) }
                .take(MAX_RESULTS)
            val gate = Semaphore(2)
            coroutineScope {
                ranked.map { c -> async { gate.withPermit { runCatching { toSubtitle(c, season, episode) }.getOrNull() } } }.awaitAll()
            }.filterNotNull()
        }

    private suspend fun chatIdOf(username: String): Long? {
        chatIds[username.lowercase()]?.let { return it }
        val chat = runCatching { call(TdApi.SearchPublicChat().apply { this.username = username }) }.getOrNull() ?: return null
        chatIds[username.lowercase()] = chat.id
        return chat.id
    }

    private fun buildQueries(info: TitleInfo, season: Int?, episode: Int?): List<String> {
        val names = listOfNotNull(info.english, info.hebrew).filter { it.isNotBlank() }.distinct()
        return if (season != null && episode != null) {
            names.map { "$it S%02dE%02d".format(season, episode) } + names.map { "$it S%02d".format(season) } + names
        } else {
            names.flatMap { n -> listOfNotNull(info.year?.let { "$n $it" }, n) }
        }.distinct().take(6)
    }

    /** The file's name has every word of the title (English or Hebrew), and the episode when there is one. */
    private fun relevant(name: String, info: TitleInfo, season: Int?, episode: Int?): Boolean {
        val n = words(name)
        val titleOk = listOfNotNull(info.english, info.hebrew).any { t -> words(t).all { it in n } }
        if (!titleOk) return false
        if (season == null || episode == null) return true
        val lower = name.lowercase()
        val exact = Regex("s0*${season}[ ._-]?e0*${episode}(?![0-9])").containsMatchIn(lower) ||
            Regex("(?<![0-9])${season}x0*${episode}(?![0-9])").containsMatchIn(lower)
        // A season pack (zip) is unpacked and the episode picked from inside it.
        val pack = lower.endsWith(".zip") && Regex("s0*${season}(?![0-9e])|season[ ._-]?0*${season}(?![0-9])").containsMatchIn(lower)
        return exact || pack
    }

    /** More shared release words with the video file (group, source, resolution) and the year rank higher. */
    private fun score(name: String, info: TitleInfo, filename: String?, season: Int?, episode: Int?): Int {
        val n = words(name)
        var s = 0
        if (filename != null) {
            val titleWords = words(info.english) + words(info.hebrew.orEmpty())
            s += (words(filename) - titleWords).count { it.length > 1 && it in n } * 3
        }
        if (info.year != null && info.year.toString() in n) s += 2
        if (season != null && episode != null && !name.lowercase().endsWith(".zip")) s += 2
        if (Regex("[\\u0590-\\u05FF]").containsMatchIn(name) || "heb" in n || "hebrew" in n) s += 1
        return s
    }

    // "Don't" and "Dont" are the same word: file names leave the apostrophe out.
    private fun words(text: String): Set<String> =
        text.lowercase().replace(Regex("['\u2019\u2018`\u05F3\u05F4\"]"), "").split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotBlank() && it !in STOP_WORDS }.toSet()

    private suspend fun toSubtitle(c: Candidate, season: Int?, episode: Int?): Subtitle? {
        val file = call(TdApi.DownloadFile().apply {
            fileId = c.fileId
            priority = 16
            offset = 0
            limit = 0
            synchronous = true
        })
        val path = file.local?.path?.takeIf { file.local.isDownloadingCompleted && it.isNotBlank() } ?: return null
        val raw = File(path)
        if (!raw.isFile || raw.length() > MAX_FILE_BYTES) return null
        val (bytes, ext) = if (c.name.lowercase().endsWith(".zip")) {
            unzipBest(raw, season, episode) ?: return null
        } else {
            raw.readBytes() to (subtitleExt(c.name) ?: return null)
        }
        val text = decode(bytes).trimStart('\uFEFF')
        if (text.isBlank()) return null
        val dir = File(context.cacheDir, OUT_DIR).apply { mkdirs() }
        val out = File(dir, "tg_${c.chatId}_${c.messageId}.$ext")
        out.writeText(text, Charsets.UTF_8)
        return Subtitle(
            id = "telegram:${c.chatId}:${c.messageId}",
            url = "file://" + out.absolutePath,
            lang = languageOf(text),
            addonName = "Telegram",
            addonLogo = null,
            label = c.name.take(120)
        )
    }

    /** The subtitle inside a zip: the episode's when there is one, otherwise the biggest. */
    private fun unzipBest(zip: File, season: Int?, episode: Int?): Pair<ByteArray, String>? {
        val entries = ArrayList<Pair<String, ByteArray>>()
        ZipInputStream(zip.inputStream().buffered()).use { zin ->
            var total = 0L
            while (true) {
                val e = zin.nextEntry ?: break
                if (e.isDirectory || subtitleExt(e.name, allowZip = false) == null) continue
                val data = zin.readBytes()
                total += data.size
                if (data.size > MAX_FILE_BYTES || total > MAX_FILE_BYTES * 4 || entries.size > 200) return null
                entries += e.name to data
            }
        }
        if (entries.isEmpty()) return null
        val pick = if (season != null && episode != null) {
            entries.firstOrNull { (n, _) ->
                val l = n.lowercase()
                Regex("s0*${season}[ ._-]?e0*${episode}(?![0-9])").containsMatchIn(l) ||
                    Regex("(?<![0-9])${season}x0*${episode}(?![0-9])").containsMatchIn(l)
            } ?: return null
        } else entries.maxByOrNull { it.second.size }!!
        return pick.second to (subtitleExt(pick.first, allowZip = false) ?: "srt")
    }

    /** UTF-8 when it is valid UTF-8, otherwise Windows-1255 (how older Hebrew subtitles are saved). */
    private fun decode(bytes: ByteArray): String {
        val utf8 = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            utf8.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: java.nio.charset.CharacterCodingException) {
            runCatching { String(bytes, charset("windows-1255")) }.getOrElse { String(bytes, Charsets.ISO_8859_1) }
        }
    }

    private fun languageOf(text: String): String {
        val sample = text.take(20_000)
        val hebrew = sample.count { it in '\u0590'..'\u05FF' }
        val latin = sample.count { it in 'a'..'z' || it in 'A'..'Z' }
        return if (hebrew > latin / 3) "he" else "en"
    }

    private fun subtitleExt(name: String, allowZip: Boolean = true): String? {
        val ext = name.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "srt", "ass", "ssa", "vtt" -> ext
            "zip" -> if (allowZip) ext else null
            else -> null
        }
    }

    private fun cleanOldFiles() {
        val cutoff = System.currentTimeMillis() - 3L * 24 * 60 * 60 * 1000
        File(context.cacheDir, OUT_DIR).listFiles()?.forEach { if (it.lastModified() < cutoff) it.delete() }
    }

    /** The English and Hebrew names and the year from TMDB (by the IMDb id). */
    private fun titleInfo(imdbId: String): TitleInfo? {
        titles[imdbId]?.let { return it }
        val key = NachosKeys.tmdb.takeIf { it.isNotBlank() } ?: return null
        fun find(lang: String): org.json.JSONObject? = runCatching {
            val url = java.net.URL("https://api.themoviedb.org/3/find/$imdbId?api_key=${java.net.URLEncoder.encode(key, "UTF-8")}&external_source=imdb_id&language=$lang")
            val conn = url.openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = 8_000
            conn.readTimeout = 8_000
            try {
                if (conn.responseCode != 200) return@runCatching null
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val o = org.json.JSONObject(body)
                o.optJSONArray("movie_results")?.optJSONObject(0) ?: o.optJSONArray("tv_results")?.optJSONObject(0)
            } finally { conn.disconnect() }
        }.getOrNull()
        val en = find("en-US") ?: return null
        val he = find("he-IL")
        val english = en.optString("title").ifBlank { en.optString("name") }.ifBlank { return null }
        val hebrew = he?.let { h -> h.optString("title").ifBlank { h.optString("name") } }?.takeIf { it.isNotBlank() && it != english }
        val date = en.optString("release_date").ifBlank { en.optString("first_air_date") }
        val info = TitleInfo(english, hebrew, date.take(4).toIntOrNull())
        titles[imdbId] = info
        return info
    }

    /** "The.Matrix.1999.1080p.BluRay.x264.mkv" → The Matrix (1999), when TMDB can't be asked. */
    private fun titleFromFilename(filename: String?): TitleInfo? {
        val base = filename?.substringAfterLast('/')?.substringBeforeLast('.')?.takeIf { it.isNotBlank() } ?: return null
        val m = Regex("^(.+?)[ ._(\\[-]+((?:19|20)\\d{2})(?![0-9])").find(base)
        val ep = Regex("[ ._-][Ss]\\d{1,2}[Ee]\\d").find(base)
        val title = (m?.groupValues?.get(1) ?: if (ep != null) base.substring(0, ep.range.first) else base)
            .replace(Regex("[._]+"), " ").trim()
        if (title.length < 2) return null
        return TitleInfo(title, null, m?.groupValues?.get(2)?.toIntOrNull())
    }

    companion object {
        private const val TAG = "NachosTelegram"
        private const val KEY_SIGNED_IN = "signed_in"
        private const val OUT_DIR = "telegram-subs"
        private const val READY_WAIT_MS = 10_000L
        private const val SEARCH_LIMIT = 50
        private const val MAX_RESULTS = 5
        private const val MAX_FILE_BYTES = 5L * 1024 * 1024
        private val STOP_WORDS = setOf("the", "a", "an", "and", "of")
    }
}

@dagger.hilt.EntryPoint
@dagger.hilt.InstallIn(dagger.hilt.components.SingletonComponent::class)
interface NachosTelegramEntryPoint {
    fun nachosTelegram(): NachosTelegram
}
