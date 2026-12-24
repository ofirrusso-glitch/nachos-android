package com.nuvio.tv.nachos

import android.content.Context
import android.os.Build
import android.util.Log
import com.nuvio.tv.BuildConfig
import com.nuvio.tv.core.sync.SyncClientIdentity
import com.nuvio.tv.data.mediaserver.ServerFailure
import com.nuvio.tv.data.mediaserver.ServerRepository
import com.nuvio.tv.data.mediaserver.ServerSignIn
import com.nuvio.tv.domain.repository.AddonRepository
import com.nuvio.tv.livetv.data.LiveTvPreferences
import com.nuvio.tv.livetv.data.LiveTvRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

sealed interface NachosAccountState {
    data object Loading : NachosAccountState
    data object SignedOut : NachosAccountState

    /** Access ended on this device: turned off, expired, signed out by the owner, or deleted. */
    data class TurnedOff(val userName: String, val reason: NachosAccountException.Reason) : NachosAccountState

    data class Ready(
        val session: NachosSession,
        val config: NachosConfig?,
        /** True while the backend cannot be reached; the last setup keeps working. */
        val offline: Boolean = false
    ) : NachosAccountState
}

/**
 * Keeps this device in step with what the owner set up in the Nachos dashboard: signs in,
 * registers the device, downloads the versioned configuration, connects the assigned media
 * servers with tokens the backend obtains, adds and removes assigned add-ons, and clears
 * everything when access ends.
 */
@Singleton
class NachosAccountManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val client: NachosAccountClient,
    private val identity: SyncClientIdentity,
    private val servers: ServerRepository,
    private val addons: AddonRepository,
    private val liveTv: LiveTvRepository,
    private val liveTvPrefs: LiveTvPreferences,
    private val playerSettings: com.nuvio.tv.data.local.PlayerSettingsDataStore,
    private val tmdbSettings: com.nuvio.tv.data.local.TmdbSettingsDataStore,
    private val profileManager: dagger.Lazy<com.nuvio.tv.core.profile.ProfileManager>,
    private val layoutPrefs: dagger.Lazy<com.nuvio.tv.data.local.LayoutPreferenceDataStore>
) {
    private val prefs = context.getSharedPreferences("nachos_backend_account", Context.MODE_PRIVATE)
    init { NachosDubMemory.init(context) }
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private var loop: Job? = null

    private val mutableState = MutableStateFlow<NachosAccountState>(NachosAccountState.Loading)
    val state: StateFlow<NachosAccountState> = mutableState.asStateFlow()

    private val mutableSources = MutableStateFlow<List<NachosSourceStatus>>(emptyList())
    /** Every assigned source and whether it works on this device. */
    val sources: StateFlow<List<NachosSourceStatus>> = mutableSources.asStateFlow()

    private val mutableLanguageChanges = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 1)
    /** The owner changed this person's app language: the screens are rebuilt in it. */
    val languageChanges: kotlinx.coroutines.flow.SharedFlow<String> = mutableLanguageChanges

    /** This install's id on the backend (one per device; counted against the device limit). */
    val deviceId: String get() = "nachos-" + identity.currentClientId()

    init {
        // The old Jellyfin-based account store is no longer used.
        context.deleteSharedPreferences("nachos_account")
        val session = readSession()
        val endedUser = prefs.getString(KEY_ENDED_USER, null)
        val endedReason = prefs.getString(KEY_ENDED_REASON, null)
            ?.let { name -> NachosAccountException.Reason.entries.firstOrNull { it.name == name } }
        mutableState.value = when {
            session != null -> NachosAccountState.Ready(session, readConfig())
            endedUser != null && endedReason != null -> NachosAccountState.TurnedOff(endedUser, endedReason)
            else -> NachosAccountState.SignedOut
        }
    }

    /** Called whenever the app comes to the front: starts the periodic check, or checks now. */
    private var profileWatchForSync: kotlinx.coroutines.Job? = null

    /**
     * The account's sources are applied to the profile in use; picking or switching a profile
     * (right after signing in, for example) applies them again, so nothing waits for
     * "Check for changes".
     */
    private fun watchActiveProfile() {
        if (profileWatchForSync?.isActive == true) return
        profileWatchForSync = scope.launch {
            var first = true
            profileManager.get().activeProfileId.collectLatest {
                if (first) { first = false; return@collectLatest }
                // The profile's subtitle languages at once, from the settings this TV has: a video started
                // in the first seconds (or without a connection) used to look for English ones.
                readConfig()?.let { config -> runCatching { applyPlayerPreferences(config) } }
                // The profile's own stores (add-ons, servers, Live TV) switch over a moment after
                // the profile does: apply a few times so nothing lands in the previous profile.
                for (wait in PROFILE_CHECKS_MS) {
                    delay(wait)
                    runCatching { refresh(force = true) }
                }
            }
        }
    }

    fun onForeground() {
        watchActiveProfile()
        if (loop?.isActive == true) {
            scope.launch { runCatching { refresh() } }
        } else {
            loop = scope.launch {
                // At app start the first check can run before Live TV and the servers are ready:
                // a second one shortly after fills in anything that was missed.
                runCatching { refresh() }
                delay(15_000L)
                while (isActive) {
                    runCatching { refresh() }
                    refreshLibraries()
                    delay(REFRESH_INTERVAL_MS)
                }
            }
        }
    }

    private var librariesAt = 0L

    /**
     * The libraries on each media server, asked for again now and then. They used to be read once, when
     * the server was connected: a library added to it later was in no list and in no search.
     */
    private suspend fun refreshLibraries() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (librariesAt != 0L && now - librariesAt < LIBRARIES_EVERY_MS) return
        librariesAt = now
        for (connection in servers.uiState.value.enabledConnections) {
            try {
                servers.refreshLibraries(connection.id)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                librariesAt = 0L // not reachable now: at the next check
            }
        }
    }

    fun refreshNow() {
        librariesAt = 0L
        scope.launch { runCatching { refresh(force = true) } }
    }

    suspend fun signIn(username: String, password: String) {
        signInWith(client.signIn(username, password))
    }

    /** QR sign-in: a code for this TV to show; [pollLink] then waits for a phone to approve it. */
    suspend fun startLink(): NachosLinkCode = client.linkStart(deviceModel(), deviceId)

    /** True once the phone approved [code] and this TV is signed in; false while still waiting. */
    suspend fun pollLink(code: NachosLinkCode): Boolean {
        val session = client.linkPoll(code) ?: return false
        signInWith(session)
        return true
    }

    /** The address the QR code opens (the owner's link page), or null when none is set. */
    fun linkPage(): String? = prefs.getString(KEY_LINK_PAGE, null)?.takeIf { it.startsWith("https://") }
        ?: com.nuvio.tv.BuildConfig.NACHOS_LINK_PAGE.takeIf { it.startsWith("https://") }

    /** What the QR code holds: the link page with the code and the backend's public address and key. */
    fun linkUrl(code: NachosLinkCode): String? {
        val page = linkPage() ?: return null
        fun enc(v: String) = java.net.URLEncoder.encode(v, "UTF-8")
        return page.substringBefore('#') + "#c=" + code.code + "&u=" + enc(client.backendUrl) + "&k=" + enc(client.publicKey)
    }

    private suspend fun signInWith(session: NachosSession) {
        mutex.withLock {
            try {
                client.registerDevice(session, deviceId, deviceModel(), BuildConfig.VERSION_NAME)
            } catch (error: NachosAccountException) {
                client.signOut(session)
                throw error
            }
            val previousUser = prefs.getString(KEY_LAST_USER_ID, null)
            val otherAccount = previousUser != null && session.userId.isNotBlank() && previousUser != session.userId
            writeSession(session)
            prefs.edit().putString(KEY_LAST_USER_ID, session.userId).apply()
            if (otherAccount) {
                // Another account than the last one on this TV (the last one's access ended):
                // its profiles stay off this account; the new account's own profiles come from
                // the backend, or a single fresh one.
                runCatching {
                    profileManager.get().replaceAllProfiles(listOf(com.nuvio.tv.domain.model.UserProfile(id = 1, name = session.userName.ifBlank { "Nachos" }, avatarColorHex = "#1E88E5")))
                }
                prefs.edit().putBoolean(KEY_PROFILES_PULLED, true).apply()
            }
            prefs.edit().remove(KEY_ENDED_USER).remove(KEY_ENDED_REASON).remove(KEY_VERSION)
                .remove(KEY_APPLIED_LANGUAGE).remove(KEY_APPLIED_PLAYER).remove(KEY_PROFILES_PULLED)
                .remove(KEY_PROFILES_SYNCED).apply()
            if (otherAccount) prefs.edit().putBoolean(KEY_PROFILES_PULLED, true).apply()
            prefs.edit().apply { prefs.all.keys.filter { it.startsWith(KEY_APPLIED_PLAYER) }.forEach { remove(it) } }.apply()
            mutableState.value = NachosAccountState.Ready(session, readConfig())
            syncLocked(session)
        }
        // Right after sign-in the rest of the app is still starting (profiles, Live TV, servers).
        // Check again shortly, so everything assigned shows up without "Check for changes".
        scope.launch {
            for (wait in AFTER_SIGN_IN_CHECKS_MS) {
                delay(wait)
                runCatching { refresh(force = true) }
            }
        }
    }

    /** Signs this device out by choice; the account's sources are removed from it. */
    /**
     * Signs this device out by choice. Everything of this account leaves the TV: its sources and
     * all its data (profiles, watch history, Continue watching, library, settings), so the next
     * person who signs in starts clean and nothing of one account shows up in another. The app
     * closes when its data is cleared and opens on the sign-in screen.
     */
    suspend fun signOut() = mutex.withLock {
        runCatching { readSession()?.let { client.signOut(it) } }
        runCatching { removeManagedSources() }
        prefs.edit().clear().apply()
        mutableState.value = NachosAccountState.SignedOut
        wipeLocalData()
        Unit
    }

    private fun wipeLocalData() {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
        if (am?.clearApplicationUserData() != true) Log.w(TAG, "Local data not cleared")
    }

    /**
     * Address and headers for calling one of the backend's server functions as this person
     * (e.g. built-in subtitles). Null when nobody is signed in or the session can't be renewed.
     */
    suspend fun backendAccess(function: String): NachosBackendAccess? {
        if (mutableState.value !is NachosAccountState.Ready || !client.isConfigured) return null
        var session = readSession() ?: return null
        if (session.expiresAt - System.currentTimeMillis() <= TOKEN_MARGIN_MS) {
            session = mutex.withLock {
                val latest = readSession() ?: return null
                runCatching { freshSession(latest) }.getOrNull()
            } ?: return null
        }
        return NachosBackendAccess(
            url = client.functionUrl(function),
            headers = mapOf("apikey" to client.publicKey, "Authorization" to "Bearer ${session.accessToken}")
        )
    }

    suspend fun refresh(force: Boolean = false) = mutex.withLock {
        val session = readSession() ?: return@withLock
        syncLocked(session, force)
        Unit
    }

    /** What was last applied: config version and profile. Unchanged and all working: nothing to redo. */
    private var lastApplied: String? = null

    /** The owner's collections changed, and the new ones couldn't be fetched yet. */
    private var collectionsPending = false

    // ───────────── Sync ─────────────

    private suspend fun syncLocked(start: NachosSession, force: Boolean = true) {
        var session = start
        try {
            session = freshSession(session)
            val config = try {
                client.config(session, deviceId, prefs.getLong(KEY_VERSION, 0L))
            } catch (error: NachosAccountException) {
                when (error.reason) {
                    NachosAccountException.Reason.SESSION_ENDED -> {
                        // The access token was refused early (e.g. clock difference): renew once and retry.
                        session = client.refresh(session).also(::writeSession)
                        client.config(session, deviceId, prefs.getLong(KEY_VERSION, 0L))
                    }
                    NachosAccountException.Reason.DEVICE_NOT_REGISTERED -> {
                        // Registration was lost (e.g. the owner removed a signed-out device): register again.
                        client.registerDevice(session, deviceId, deviceModel(), BuildConfig.VERSION_NAME)
                        client.config(session, deviceId, 0L)
                    }
                    else -> throw error
                }
            }
            val current = if (config != null) {
                writeConfig(config)
                config
            } else {
                readConfig()
            }
            mutableState.value = NachosAccountState.Ready(session, current)
            if (current != null) {
                // Applied again when the owner changed something, the profile changed, something
                // isn't working yet, or on "Check for changes"; otherwise the quick check is enough.
                val key = "${current.version}|${runCatching { profileManager.get().activeProfileId.value }.getOrDefault(0)}"
                val allWorking = mutableSources.value.isNotEmpty() &&
                    mutableSources.value.all { it.state == NachosSourceStatus.State.WORKING }
                if (force || config != null || key != lastApplied || !allWorking) {
                    apply(session, current)
                    // What couldn't be fetched is tried again at the next check, not at the next change.
                    lastApplied = if (collectionsPending) null else key
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: NachosAccountException) {
            if (error.endsAccess) {
                endAccess(session, error.reason)
            } else {
                Log.w(TAG, "Sync failed: ${error.reason}")
                mutableState.value = NachosAccountState.Ready(session, readConfig(), offline = true)
            }
        } catch (error: Exception) {
            // No network yet, a server not answering…: try again soon instead of waiting for a button.
            Log.w(TAG, "Sync failed: ${error.javaClass.simpleName}")
            mutableState.value = NachosAccountState.Ready(session, readConfig(), offline = true)
            lastApplied = null
        }
    }

    private suspend fun freshSession(session: NachosSession): NachosSession {
        if (session.expiresAt - System.currentTimeMillis() > TOKEN_MARGIN_MS) return session
        val renewed = client.refresh(session)
        writeSession(renewed)
        return renewed
    }

    private suspend fun apply(session: NachosSession, config: NachosConfig) {
        val statuses = mutableListOf<NachosSourceStatus>()
        runCatching { applyLanguage(config) }.onFailure { Log.w(TAG, "Language not applied: ${it.javaClass.simpleName}") }
        runCatching { applyPlayerPreferences(config) }.onFailure { Log.w(TAG, "Preferences not applied: ${it.javaClass.simpleName}") }
        // The keys Home needs, then who is watching: both are immediate.
        config.app?.tmdbKey?.takeIf { it.isNotBlank() && it != NachosKeys.tmdb }?.let { NachosKeys.setTmdb(context, it) }
        runCatching { applyProfiles(session, config) }.onFailure { Log.w(TAG, "Profiles not applied: ${it.javaClass.simpleName}") }
        // The media server doesn't wait for collections, posters and today's list any more (dozens of requests
        // the first time): Home shows the server's titles, so it is what the first start is about.
        kotlinx.coroutines.coroutineScope {
            val appSettings = async {
                runCatching { applyApp(session, config) }.onFailure {
                    if (it is CancellationException) throw it
                    Log.w(TAG, "App settings not applied: ${it.javaClass.simpleName}")
                }
            }
            // Each kind on its own, so one that fails doesn't keep the others from being added.
            runCatching { applyServers(session, config, statuses) }.onFailure {
                if (it is CancellationException) throw it
                if (it is NachosAccountException && it.endsAccess) throw it
                Log.w(TAG, "Servers not applied: ${it.javaClass.simpleName}")
                statuses += NachosSourceStatus("", "server", NachosSourceStatus.State.PROBLEM, "not_applied")
            }
            runCatching { applyAddons(config, statuses) }.onFailure {
                if (it is CancellationException) throw it
                Log.w(TAG, "Add-ons not applied: ${it.javaClass.simpleName}")
            }
            runCatching { applyIptv(config, statuses) }.onFailure {
                if (it is CancellationException) throw it
                Log.w(TAG, "Live TV not applied: ${it.javaClass.simpleName}")
                statuses += NachosSourceStatus("", "iptv", NachosSourceStatus.State.PROBLEM, "not_applied")
            }
            mutableSources.value = statuses.toList()
            appSettings.await()
        }
        // Told again now that the add-ons are in: a list from one of them isn't "missing".
        tellShown(session, dagger.hilt.android.EntryPointAccessors.fromApplication(
            context.applicationContext, NachosKidsEntryPoint::class.java).nachosCollections())
    }

    /**
     * The owner's app settings: the movie-database key (titles, descriptions, cast photos and
     * posters in the app's language) and the QR sign-in page.
     */
    private suspend fun applyApp(session: NachosSession, config: NachosConfig) {
        NachosDownloads.ask = ::mayDownload
        NachosDownloads.set(context, config.permissions.downloads)
        val app = config.app ?: return
        prefs.edit().putString(KEY_LINK_PAGE, app.linkPage.trim()).apply()
        if (app.tmdbKey.isNotBlank() && app.tmdbKey != NachosKeys.tmdb) NachosKeys.setTmdb(context, app.tmdbKey)
        // The owner's poster style, on the profile in use (each profile keeps its own setting).
        runCatching {
            val profile = profileManager.get().activeProfileId.value
            NachosKeys.setCollectionTitles(context, app.collectionTitles)
            NachosPosters.setStyle(context, app.posterStyle?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.toString())
            // The app's own design, and plain posters, go over TMDB's picture; only "service" asks another site for one.
            val wanted = if (NachosPosters.style.mode != NachosPosterStyle.Mode.SERVICE) "" else app.posterPattern.trim().ifEmpty { NachosKeys.DEFAULT_POSTER_PATTERN }
            val key = "poster_applied_p$profile"
            val prefsLayout = layoutPrefs.get()
            // Also re-applied when the profile's own setting differs (e.g. a profile made later,
            // or the old style without ratings).
            if (prefs.getString(key, null) != wanted || prefsLayout.customPosterUrlPattern.first() != wanted) {
                prefsLayout.setCustomPosterUrlPattern(wanted)
                prefs.edit().putString(key, wanted).apply()
            }
            // Posters everywhere (Home, collections, search, library, details) on every profile.
            runCatching { prefsLayout.nachosEnableAllPosterScreens() }
        }
        // The owner's profile pictures (public addresses in the backend's storage).
        runCatching {
            NachosAvatars.save(context, app.avatars.filter { it.id.isNotBlank() && it.path.isNotBlank() }.mapIndexed { i, a ->
                com.nuvio.tv.data.remote.supabase.AvatarCatalogItem(
                    id = a.id, displayName = a.name, imageUrl = client.publicFile("nachos-avatars", a.path),
                    category = a.category, sortOrder = i
                )
            })
        }.onFailure { Log.w(TAG, "Pictures not applied: ${it.javaClass.simpleName}") }
        // The MDBList key adds curated lists to the built-in collections, so they are rebuilt when it changes.
        NachosKeys.setMdbList(context, app.mdblistKey)
        // Telegram subtitles: the owner's Telegram app id and the channels to search.
        runCatching { NachosKeys.setTelegram(context, app.telegramApiId, app.telegramApiHash, app.telegramSubChannels) }
        // The Home screen the owner published: a new version puts its row order on this TV
        // (replacing a row order changed by hand), so every TV shows the same Home.
        runCatching {
            val layout = app.homeLayout?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.toString()
            if (NachosKeys.setHomeLayout(context, layout)) layoutPrefs.get().setHomeCatalogOrderKeys(emptyList())
        }
        // The owner's collections, fetched only when they changed.
        collectionsPending = false
        runCatching { applyCollections(session, app.collectionsVersion) }
            .onFailure {
                if (it is CancellationException) throw it
                collectionsPending = true
                Log.w(TAG, "Collections not applied: ${it.javaClass.simpleName}")
            }
        // The posters the owner made. A server without them yet (an older setup) has none.
        // These three are extras on the screen: they arrive when they arrive.
        scope.launch { syncDubbed(session) }
        scope.launch { refreshToday(session) }
        scope.launch { runCatching {
            val answer = client.postersInUse(session, NachosPosterLibrary.version)
            NachosPosterLibrary.set(context, answer) { client.publicFile("nachos-posters", it) }
        }.onFailure {
            if (it is CancellationException) throw it
            Log.w(TAG, "Posters not applied: ${it.javaClass.simpleName}")
        } }
        if (NachosKeys.tmdb.isBlank()) return
        // Everything from TMDB, always in the app's own language.
        val language = nachosAppLanguage()
        val current = tmdbSettings.settings.first()
        if (!current.enabled) tmdbSettings.setEnabled(true)
        if (!current.useBasicInfo) tmdbSettings.setUseBasicInfo(true)
        if (!current.useArtwork) tmdbSettings.setUseArtwork(true)
        if (!current.useCredits) tmdbSettings.setUseCredits(true)
        if (!current.useDetails) tmdbSettings.setUseDetails(true)
        if (!current.useEpisodes) tmdbSettings.setUseEpisodes(true)
        if (current.language != language) tmdbSettings.setLanguage(language)
    }

    /** Dubbed titles known to the account come here, and what only this TV knows goes there. */
    private suspend fun syncDubbed(session: NachosSession) {
        NachosDubMemory.init(context)
        try {
            val gone = NachosDubMemory.gone()
            gone.forEach { client.dubbedMark(session, it, false) }
            val remote = client.dubbedList(session)
            (NachosDubMemory.known() - remote).take(200).forEach { client.dubbedMark(session, it, true) }
            NachosDubMemory.merge(remote, gone)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A server without 4-nachos-dubbed.sql: remembered on this TV only.
            Log.d(TAG, "Dubbed titles not shared: ${e.javaClass.simpleName}")
        }
    }

    /** Today's places on the posters: asked for at most every six hours, one small answer for all of them. */
    private suspend fun refreshToday(session: NachosSession) {
        if (System.currentTimeMillis() - NachosPosters.todayAskedAt < 6 * 3_600_000L) return
        try {
            NachosPosters.setToday(context, client.today(session))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Today's list not read: ${e.javaClass.simpleName}")
        }
    }

    private suspend fun applyCollections(session: NachosSession, version: String) {
        val collections = dagger.hilt.android.EntryPointAccessors.fromApplication(
            context.applicationContext, NachosKidsEntryPoint::class.java
        ).nachosCollections()
        if (version != collections.ownerVersion()) {
            val text = if (version.isEmpty()) null else client.collections(session)
            collections.setOwner(version, text)
        }
        // (Cheap when nothing changed; a new Home layout can ask for other built-in collections.)
        collections.ensure(profileManager.get().activeProfileId.value)
    }

    /** Tells the dashboard what this TV really made of the published collections, when that changed. */
    private suspend fun tellShown(session: NachosSession, collections: NachosCollections) {
        runCatching {
            val installed = addons.getInstalledAddons().first().map { it.id }.toSet()
            val (cards, missing) = collections.ownerShown(installed)
            val version = collections.ownerVersion()
            val told = "$version|$cards|${missing.joinToString(",")}"
            if (prefs.getString(KEY_SHOWN_TOLD, null) == told) return
            client.collectionsShown(session, deviceId, version, cards, missing)
            prefs.edit().putString(KEY_SHOWN_TOLD, told).apply()
        }.onFailure {
            if (it is CancellationException) throw it
            Log.d(TAG, "Shown collections not told: ${it.javaClass.simpleName}")
        }
    }

    /**
     * Profiles are kept on the backend, so every TV of the account shows the same ones (with the
     * kids setting). The first time, a TV whose account has none yet sends its own.
     */
    private suspend fun applyProfiles(session: NachosSession, config: NachosConfig) {
        val manager = profileManager.get()
        val local = manager.profiles.value
        if (config.profiles.isEmpty()) {
            if (!prefs.getBoolean(KEY_PROFILES_PULLED, false)) {
                prefs.edit().putBoolean(KEY_PROFILES_PULLED, true).apply()
                pushProfiles(session, local.map { it.toRef() })
            }
            return
        }
        val byId = local.associateBy { it.id }
        val wanted = config.profiles.sortedBy { it.id }.map { ref ->
            val mine = byId[ref.id]
            (mine ?: com.nuvio.tv.domain.model.UserProfile(id = ref.id, name = ref.name, avatarColorHex = ref.color)).copy(
                name = ref.name,
                avatarColorHex = ref.color,
                avatarId = ref.avatarId ?: mine?.avatarId,
                isKids = ref.kids && ref.id != 1
            )
        }
        prefs.edit().putBoolean(KEY_PROFILES_PULLED, true)
            .putString(KEY_PROFILES_SYNCED, json.encodeToString(kotlinx.serialization.builtins.ListSerializer(NachosProfileRef.serializer()), wanted.map { it.toRef() }))
            .apply()
        if (wanted != local) manager.replaceAllProfiles(wanted)
        startProfileWatch()
    }

    private var profileWatch: kotlinx.coroutines.Job? = null

    /** Profiles made or changed on this TV go to the backend (and so to the account's other TVs). */
    @OptIn(kotlinx.coroutines.FlowPreview::class)
    private fun startProfileWatch() {
        if (profileWatch?.isActive == true) return
        profileWatch = scope.launch {
            profileManager.get().profiles
                .debounce(2_000L)
                .collect { list ->
                    if (!prefs.getBoolean(KEY_PROFILES_PULLED, false)) return@collect
                    val refs = list.map { it.toRef() }
                    val synced = prefs.getString(KEY_PROFILES_SYNCED, null)
                    val now = json.encodeToString(kotlinx.serialization.builtins.ListSerializer(NachosProfileRef.serializer()), refs)
                    if (synced == now) return@collect
                    val session = readSession() ?: return@collect
                    runCatching { pushProfiles(mutex.withLock { freshSession(session) }, refs) }
                        .onFailure { Log.w(TAG, "Profiles not saved: ${it.javaClass.simpleName}") }
                }
        }
    }

    private suspend fun pushProfiles(session: NachosSession, refs: List<NachosProfileRef>) {
        client.saveProfiles(session, refs)
        prefs.edit().putString(KEY_PROFILES_SYNCED,
            json.encodeToString(kotlinx.serialization.builtins.ListSerializer(NachosProfileRef.serializer()), refs)).apply()
    }

    private fun com.nuvio.tv.domain.model.UserProfile.toRef() =
        NachosProfileRef(id = id, name = name, color = avatarColorHex, avatarId = avatarId, kids = isKids && id != 1)

    /** One taste mark for the active profile (see NachosRecommendations). */
    suspend fun tasteSet(profileId: Int, itemKey: String, signal: Int?) {
        val session = currentSession() ?: return
        client.tasteSet(session, profileId, itemKey, signal)
    }

    /** Who is signed in on this TV, or null. */
    fun signedInUserId(): String? =
        if (mutableState.value is NachosAccountState.Ready && client.isConfigured) readSession()?.userId?.takeIf { it.isNotBlank() } else null

    /** One round of the shared history or marks (see NachosHistorySync); null when nobody is signed in. */
    suspend fun watchSync(profileId: Int, since: Long, changes: String): String? {
        val session = currentSession() ?: return null
        return client.sync(session, "nachos_watch_sync", profileId, since, changes)
    }

    /** The backend's own yes or no to a new download. */
    private suspend fun mayDownload(): Boolean {
        val session = currentSession() ?: return false
        return try {
            client.downloadAllowed(session, deviceId)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if ((e as? NachosAccountException)?.code == "downloads_off") NachosDownloads.set(context, false)
            // A backend from before v29 doesn't have this question yet (the same rule as on Apple).
            (e as? NachosAccountException)?.message?.startsWith("HTTP 404") == true
        }
    }

    suspend fun savedSync(profileId: Int, since: Long, changes: String): String? {
        val session = currentSession() ?: return null
        return client.sync(session, "nachos_saved_sync", profileId, since, changes)
    }

    suspend fun tasteSync(profileId: Int, since: Long, changes: String): String? {
        val session = currentSession() ?: return null
        return client.sync(session, "nachos_taste_sync", profileId, since, changes)
    }

    /** Titles' cards or only their ratings, as JSON text; null when nobody is signed in. */
    suspend fun cards(titles: List<String>, language: String, onlyRating: Boolean): String? {
        val session = currentSession() ?: return null
        return client.cards(session, titles, language, onlyRating)
    }

    /** What TheTVDB adds to an Israeli title, as JSON text; null when nobody is signed in. */
    suspend fun tvdbTitle(title: String, language: String): String? {
        val session = currentSession() ?: return null
        return client.tvdbTitle(session, title, language)
    }

    suspend fun tvdbSearch(query: String): String? {
        val session = currentSession() ?: return null
        return client.tvdbSearch(session, query)
    }

    /** Where this profile stands with its titles, and its taste, as JSON text. */
    suspend fun my(profileId: Int, language: String): String? {
        val session = currentSession() ?: return null
        return client.my(session, profileId, language)
    }

    suspend fun settingsSync(profileId: Int, since: Long, changes: String): String? {
        val session = currentSession() ?: return null
        return client.sync(session, "nachos_settings_sync", profileId, since, changes)
    }

    suspend fun tasteList(profileId: Int): List<NachosTaste>? {
        val session = currentSession() ?: return null
        return client.tasteList(session, profileId)
    }

    private suspend fun currentSession(): NachosSession? {
        if (mutableState.value !is NachosAccountState.Ready || !client.isConfigured) return null
        val session = readSession() ?: return null
        if (session.expiresAt - System.currentTimeMillis() > TOKEN_MARGIN_MS) return session
        return mutex.withLock { readSession()?.let { runCatching { freshSession(it) }.getOrNull() } }
    }

    /**
     * The app language the owner chose for this person (Hebrew by default). Applied when the
     * owner's choice changes, so a person can still pick another language on their own TV.
     */
    private suspend fun applyLanguage(config: NachosConfig) {
        val wanted = when (config.account.language.lowercase()) {
            "en" -> "en"
            else -> "he"
        }
        if (prefs.getString(KEY_APPLIED_LANGUAGE, null) == wanted) return
        // (A language the person chose, here or on another device, stays.)
        if ("app.language" in chosenByPerson()) { prefs.edit().putString(KEY_APPLIED_LANGUAGE, wanted).apply(); return }
        val current = context.getSharedPreferences("app_locale", Context.MODE_PRIVATE).getString("locale_tag", null)
        context.getSharedPreferences("app_locale", Context.MODE_PRIVATE).edit().putString("locale_tag", wanted).apply()
        com.nuvio.tv.LocaleCache.localeTag = wanted
        // Titles, descriptions and cast from TMDB in the same language.
        runCatching { tmdbSettings.setLanguage(wanted) }
        prefs.edit().putString(KEY_APPLIED_LANGUAGE, wanted).apply()
        if (current != wanted) mutableLanguageChanges.tryEmit(wanted)
    }

    private fun chosenByPerson(): Set<String> =
        NachosSettings.chosen(context, runCatching { profileManager.get().activeProfileId.value }.getOrDefault(0), readSession()?.userId)

    /** What the owner's defaults last set here, under the shared names of the settings. */
    fun ownersChoices(profileId: Int): Map<String, String> = buildMap {
        prefs.getString(KEY_APPLIED_LANGUAGE, null)?.let { put("app.language", NachosSettingsRules.text(it)) }
        val parts = prefs.getString("${KEY_APPLIED_PLAYER}_p$profileId", null)?.split("|")?.takeIf { it.size >= 5 } ?: return@buildMap
        put("subtitles.on", parts[2])
        put("subtitles.language", NachosSettingsRules.text(parts[1].substringBefore(",")))
        put("play.autoNext", parts[4])
    }

    /** The person's own choice; "" follows the TV. The screens are built again in it. */
    suspend fun chooseLanguage(tag: String) {
        val store = context.getSharedPreferences("app_locale", Context.MODE_PRIVATE)
        if (store.getString("locale_tag", null).orEmpty() == tag) return
        store.edit().putString("locale_tag", tag).apply()
        com.nuvio.tv.LocaleCache.localeTag = tag
        // Titles, descriptions and cast in the same language.
        runCatching { tmdbSettings.setLanguage(nachosAppLanguage()) }
        mutableLanguageChanges.tryEmit(tag)
    }

    /**
     * Subtitle languages, automatic subtitles, automatic source choice and next-episode autoplay
     * from the dashboard. Like the language, applied only when the owner changes them.
     */
    private suspend fun applyPlayerPreferences(config: NachosConfig) {
        applySmoothMotionOnce()
        val p = config.preferences
        fun bool(key: String, default: Boolean): Boolean =
            (p[key] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: default
        val languages = (p["subtitleLanguages"] as? kotlinx.serialization.json.JsonArray)
            ?.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.content?.trim()?.lowercase()?.takeIf { c -> c.isNotEmpty() } }
            ?.takeIf { it.isNotEmpty() } ?: listOf("he", "en")
        val autoSubtitles = bool("autoSubtitles", true)
        val autoSource = bool("autoSource", true)
        val autoplayNext = bool("autoplayNext", true)
        val fingerprint = listOf("v23", languages.joinToString(","), autoSubtitles, autoSource, autoplayNext).joinToString("|")
        // Player settings belong to each profile, so each profile gets them (not only the first one).
        val profile = runCatching { profileManager.get().activeProfileId.value }.getOrDefault(0)
        val appliedKey = "${KEY_APPLIED_PLAYER}_p$profile"
        // "Applied" counts only while the profile really holds a language: a store that was cleared or made
        // again (the profile was deleted and a new one took its number) would stay on English forever.
        val never = autoSubtitles && playerSettings.playerSettings.first().subtitleStyle.isPreferredLanguageSystemDefault
        if (prefs.getString(appliedKey, null) == fingerprint && !never) return

        val chosen = chosenByPerson()
        if (chosen.any { it == "subtitles.on" || it == "subtitles.language" }) {
            // The person's own choice of subtitles stays.
        } else if (autoSubtitles) {
            playerSettings.setSubtitlePreferredLanguage(languages.first())
            playerSettings.setSubtitleSecondaryLanguage(languages.getOrNull(1))
        } else {
            playerSettings.setSubtitlePreferredLanguage("none")
            playerSettings.setSubtitleSecondaryLanguage(null)
        }
        // Netflix-like: pressing Play starts the best source; the list stays one press away.
        // Always the best source automatically (manual picking isn't offered in Nachos).
        playerSettings.setStreamAutoPlayMode(com.nuvio.tv.data.local.StreamAutoPlayMode.QUALITY_RANK)
        playerSettings.setStreamListSort(com.nuvio.tv.data.local.StreamListSort.BEST_QUALITY_FIRST)
        if ("play.autoNext" !in chosen) playerSettings.setStreamAutoPlayNextEpisodeEnabled(autoplayNext)
        prefs.edit().putString(appliedKey, fingerprint).apply()
    }

    /**
     * Smooth motion, once per install (still changeable in Settings → Playback and Live TV):
     * the TV's refresh rate follows the video's frame rate (24, 25, 50, 59.94 …) and goes back
     * afterwards. Without it, 24 and 25/50 fps video on a 60 Hz output repeats frames unevenly,
     * which shows as judder ("laggy" picture), most of all on Israeli broadcasts (25/50 fps).
     */
    private suspend fun applySmoothMotionOnce() {
        if (prefs.getBoolean(KEY_SMOOTH_MOTION, false)) return
        runCatching { playerSettings.setFrameRateMatchingMode(com.nuvio.tv.data.local.FrameRateMatchingMode.START_STOP) }
        // Live TV like a DVR: pause and rewind up to 20 minutes on any channel (a rolling recording
        // of the channel you watch full screen); provider catch-up stays for older shows.
        runCatching { liveTvPrefs.updateSettings { it.copy(frameRateMode = "START_STOP", timeshiftEnabled = true, rewindAlways = true, timeshiftMinutes = maxOf(it.timeshiftMinutes, 20)) } }
        prefs.edit().putBoolean(KEY_SMOOTH_MOTION, true).apply()
    }

    private suspend fun applyServers(session: NachosSession, config: NachosConfig, statuses: MutableList<NachosSourceStatus>) {
        servers.ensureLoaded()
        val managed = readManaged().toMutableMap()
        val wanted = config.mediaServers.associateBy { it.assignmentId }
        val state = servers.uiState.value

        for ((assignmentId, ref) in wanted) {
            val existingId = managed[assignmentId]
            val existing = existingId?.let { id -> state.connections.firstOrNull { it.id == id } }
            val authLost = existingId != null && state.failures[existingId] == ServerFailure.AUTH_REQUIRED
            if (existing != null && !authLost) {
                statuses += NachosSourceStatus(ref.name, ref.kind, NachosSourceStatus.State.WORKING)
                continue
            }
            if (existingId != null) {
                servers.remove(existingId)
                managed.remove(assignmentId)
            }
            val provider = servers.providers.firstOrNull { it.id == ref.kind }
            if (provider == null) {
                statuses += NachosSourceStatus(ref.name, ref.kind, NachosSourceStatus.State.PROBLEM, "unsupported_kind")
                continue
            }
            try {
                val connection = if (ref.signsInOnDevice) {
                    // Home-network server: the owner chose to let the device sign in itself.
                    servers.connect(provider, ref.address, ref.username, ref.password)
                } else {
                    val token = client.mediaToken(
                        session = session,
                        assignmentId = assignmentId,
                        deviceId = deviceId,
                        serverDeviceId = servers.profileDeviceId(identity.currentClientId()),
                        model = deviceModel()
                    )
                    servers.connect(provider) {
                        ServerSignIn(
                            address = token.address,
                            serverName = token.serverName.ifBlank { ref.name },
                            serverId = token.serverId,
                            userId = token.userId,
                            userName = token.userName,
                            token = token.accessToken
                        )
                    }
                }
                managed[assignmentId] = connection.id
                statuses += NachosSourceStatus(ref.name, ref.kind, NachosSourceStatus.State.WORKING)
            } catch (error: CancellationException) {
                throw error
            } catch (error: NachosAccountException) {
                if (error.endsAccess) throw error
                val code = error.code ?: error.reason.name.lowercase()
                Log.w(TAG, "Media server not added: $code")
                statuses += NachosSourceStatus(ref.name, ref.kind, NachosSourceStatus.State.PROBLEM, code)
                client.reportError(session, deviceId, "media_server", "${ref.name} (${ref.kind}): $code")
            } catch (error: Exception) {
                // Errors from the device's own sign-in (ServerException carries a ServerFailure).
                val code = (error as? com.nuvio.tv.data.mediaserver.ServerException)?.failure?.name?.lowercase()
                    ?: error.javaClass.simpleName
                Log.w(TAG, "Media server not added: $code")
                statuses += NachosSourceStatus(ref.name, ref.kind, NachosSourceStatus.State.PROBLEM, "device_$code")
                client.reportError(session, deviceId, "media_server", "${ref.name} (${ref.kind}): device_$code")
            }
        }
        managed.keys.filter { it !in wanted }.forEach { assignmentId ->
            managed.remove(assignmentId)?.let(servers::remove)
        }
        writeManaged(managed)
    }

    private suspend fun applyAddons(config: NachosConfig, statuses: MutableList<NachosSourceStatus>) {
        val managed = prefs.getStringSet(KEY_MANAGED_ADDONS, emptySet()).orEmpty()
        val wanted = config.addons.map { it.url.trim() }.filter { it.isNotEmpty() }.toSet()
        config.addons.forEach { ref ->
            val url = ref.url.trim()
            if (url.isEmpty()) {
                statuses += NachosSourceStatus(ref.name, "stremio_addon", NachosSourceStatus.State.PROBLEM, "no_addon_url")
                return@forEach
            }
            val result = runCatching { addons.addAddon(url) }
            statuses += if (result.isSuccess) {
                NachosSourceStatus(ref.name, "stremio_addon", NachosSourceStatus.State.WORKING)
            } else {
                NachosSourceStatus(ref.name, "stremio_addon", NachosSourceStatus.State.PROBLEM, "addon_failed")
            }
        }
        (managed - wanted).forEach { url -> runCatching { addons.removeAddon(url) } }
        prefs.edit().putStringSet(KEY_MANAGED_ADDONS, wanted).apply()
    }

    /**
     * IPTV playlists the owner assigned, added to Live TV. A playlist whose address, login or
     * guide changed in the dashboard is replaced; one the owner removed is deleted with its data.
     */
    private suspend fun applyIptv(config: NachosConfig, statuses: MutableList<NachosSourceStatus>) {
        val managed = readManagedPlaylists().toMutableMap()
        val current = runCatching { liveTvPrefs.currentPlaylists() }.getOrDefault(emptyList()).associateBy { it.id }
        val wanted = config.iptv.associateBy { it.assignmentId }
        // Nachos: three days of past shows in the guide for catch-up, once per install. (A whole
        // week made the guide slow to load and to move through.)
        if (wanted.isNotEmpty() && !prefs.getBoolean(KEY_PAST_GUIDE_3D, false)) {
            runCatching {
                liveTvPrefs.updateSettings { it.copy(epgPastHours = 72) }
                prefs.edit().putBoolean(KEY_PAST_GUIDE_3D, true).apply()
            }
        }
        // Nachos: a clean guide like the Apple TV app: logos and names, no numbers, quality
        // badges or playlist name (once per install; still changeable in Live TV settings).
        if (wanted.isNotEmpty() && !prefs.getBoolean(KEY_CLEAN_GUIDE_2, false)) {
            runCatching {
                liveTvPrefs.updateSettings {
                    // 24-hour times, as in Israel ("21:30", not "PM 9:30").
                    it.copy(showChannelNumbers = false, showQualityBadges = false, showFrameRate = false, showPlaylistInInfo = false,
                        use24HourClock = true)
                }
                prefs.edit().putBoolean(KEY_CLEAN_GUIDE_2, true).apply()
            }
        }

        // Nachos, once per install (still changeable in Live TV settings): the channel list over
        // the picture on Left, with the highlighted channel's shows beside it, and the guide's
        // preview and show details at the top (the Nachos look).
        if (wanted.isNotEmpty() && !prefs.getBoolean(KEY_LIVE_TIVIMATE, false)) {
            runCatching {
                liveTvPrefs.updateSettings {
                    it.copy(overlayMode = true, overlayShowDetails = true, overlayKeepOpen = false,
                        showPreview = true, showProgramDetails = true, showNowLine = true)
                }
                prefs.edit().putBoolean(KEY_LIVE_TIVIMATE, true).apply()
            }
        }

        for ((assignmentId, source) in wanted) {
            val fingerprint = fingerprint(source)
            val existing = managed[assignmentId]
            val playlist = existing?.let { current[it.playlistId] }
            if (playlist != null && existing?.fingerprint == fingerprint) {
                statuses += iptvStatus(source, playlist)
                continue
            }
            if (existing != null) {
                runCatching { liveTv.removePlaylist(existing.playlistId) }
                managed.remove(assignmentId)
            }
            try {
                val id = if (source.kind == "iptv_xtream") {
                    liveTv.addXtream(
                        name = source.name,
                        server = source.url,
                        username = source.username,
                        password = source.password,
                        importVod = com.nuvio.tv.NachosFeatures.ON_DEMAND,
                        importLive = true,
                        epgUrl = source.epgUrl,
                        userAgent = source.userAgent
                    )
                } else {
                    liveTv.addPlaylist(
                        name = source.name,
                        url = source.url,
                        epgUrl = source.epgUrl,
                        userAgent = source.userAgent,
                        importVod = com.nuvio.tv.NachosFeatures.ON_DEMAND
                    )
                }
                managed[assignmentId] = ManagedPlaylist(id, fingerprint)
                statuses += NachosSourceStatus(source.name, source.kind, NachosSourceStatus.State.WORKING)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w(TAG, "Playlist not added: ${error.javaClass.simpleName}")
                statuses += NachosSourceStatus(source.name, source.kind, NachosSourceStatus.State.PROBLEM, "iptv_add_failed")
            }
        }
        managed.keys.filter { it !in wanted }.forEach { assignmentId ->
            managed.remove(assignmentId)?.let { runCatching { liveTv.removePlaylist(it.playlistId) } }
        }
        writeManagedPlaylists(managed)
    }

    /**
     * Channels and guide are told apart: a playlist whose channels loaded is working even when
     * its guide was refused, and the guide's own answer from the provider is shown with it.
     */
    private suspend fun iptvStatus(source: NachosIptvSource, playlist: com.nuvio.tv.livetv.model.PlaylistSource): NachosSourceStatus {
        val guideProblem = source.epgUrl.trim().takeIf { it.isNotEmpty() }?.let { link ->
            fun key(u: String) = u.trim().trimEnd('/').substringAfter("://").lowercase()
            runCatching { liveTvPrefs.currentEpgSources() }.getOrDefault(emptyList())
                .firstOrNull { key(it.url) == key(link) }?.lastError?.takeIf { it.isNotBlank() }
        }
        return if (playlist.lastError.isNullOrBlank()) {
            NachosSourceStatus(source.name, source.kind, NachosSourceStatus.State.WORKING,
                channelCount = playlist.channelCount, guideProblem = guideProblem)
        } else {
            NachosSourceStatus(source.name, source.kind, NachosSourceStatus.State.PROBLEM, "iptv_error",
                channelCount = playlist.channelCount, guideProblem = guideProblem)
        }
    }

    /** Changes when anything that needs a fresh download changes; never stored as plain text. */
    private fun fingerprint(source: NachosIptvSource): String {
        val raw = listOf(source.kind, source.url, source.username, source.password, source.epgUrl, source.name, source.userAgent).joinToString("\u0000")
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }

    private suspend fun removeManagedSources() {
        readManagedPlaylists().values.forEach { runCatching { liveTv.removePlaylist(it.playlistId) } }
        prefs.edit().remove(KEY_MANAGED_PLAYLISTS).apply()
        readManaged().values.forEach(servers::remove)
        prefs.getStringSet(KEY_MANAGED_ADDONS, emptySet()).orEmpty().forEach { url ->
            runCatching { addons.removeAddon(url) }
        }
        prefs.edit().remove(KEY_MANAGED_SERVERS).remove(KEY_MANAGED_ADDONS).remove(KEY_CONFIG).remove(KEY_VERSION).apply()
        mutableSources.value = emptyList()
    }

    private suspend fun endAccess(session: NachosSession, reason: NachosAccountException.Reason) {
        removeManagedSources()
        prefs.edit()
            .remove(KEY_SESSION)
            .putString(KEY_ENDED_USER, session.userName)
            .putString(KEY_ENDED_REASON, reason.name)
            .apply()
        mutableState.value = NachosAccountState.TurnedOff(session.userName, reason)
    }

    private fun deviceModel(): String = Build.MODEL.orEmpty().ifBlank { "Android TV" }

    // ───────────── Storage ─────────────

    private val managedSerializer = MapSerializer(String.serializer(), String.serializer())
    private val playlistsSerializer = MapSerializer(String.serializer(), ManagedPlaylist.serializer())

    private fun readManagedPlaylists(): Map<String, ManagedPlaylist> = prefs.getString(KEY_MANAGED_PLAYLISTS, null)?.let {
        runCatching { json.decodeFromString(playlistsSerializer, it) }.getOrNull()
    }.orEmpty()

    private fun writeManagedPlaylists(map: Map<String, ManagedPlaylist>) {
        prefs.edit().putString(KEY_MANAGED_PLAYLISTS, json.encodeToString(playlistsSerializer, map)).apply()
    }

    private fun readSession(): NachosSession? = prefs.getString(KEY_SESSION, null)?.let {
        runCatching { json.decodeFromString(NachosSession.serializer(), it) }.getOrNull()
    }

    private fun writeSession(session: NachosSession) {
        prefs.edit().putString(KEY_SESSION, json.encodeToString(NachosSession.serializer(), session)).apply()
    }

    private fun readConfig(): NachosConfig? = prefs.getString(KEY_CONFIG, null)?.let {
        runCatching { json.decodeFromString(NachosConfig.serializer(), it) }.getOrNull()
    }

    private fun writeConfig(config: NachosConfig) {
        prefs.edit()
            .putString(KEY_CONFIG, json.encodeToString(NachosConfig.serializer(), config))
            .putLong(KEY_VERSION, config.version)
            .apply()
    }

    private fun readManaged(): Map<String, String> = prefs.getString(KEY_MANAGED_SERVERS, null)?.let {
        runCatching { json.decodeFromString(managedSerializer, it) }.getOrNull()
    }.orEmpty()

    private fun writeManaged(map: Map<String, String>) {
        prefs.edit().putString(KEY_MANAGED_SERVERS, json.encodeToString(managedSerializer, map)).apply()
    }

    private companion object {
        const val TAG = "NachosAccount"
        const val KEY_SESSION = "session"
        const val KEY_CONFIG = "config"
        const val KEY_VERSION = "config_version"
        const val KEY_SHOWN_TOLD = "collections_shown_told"
        const val KEY_MANAGED_SERVERS = "managed_servers"
        const val KEY_MANAGED_ADDONS = "managed_addons"
        const val KEY_MANAGED_PLAYLISTS = "managed_playlists"
        const val KEY_ENDED_USER = "ended_user"
        const val KEY_ENDED_REASON = "ended_reason"
        const val KEY_APPLIED_LANGUAGE = "applied_language"
        const val KEY_APPLIED_PLAYER = "applied_player_preferences"
        const val KEY_PAST_GUIDE_3D = "past_guide_3d"
        const val KEY_LIVE_TIVIMATE = "live_look_v17"
        const val KEY_SMOOTH_MOTION = "smooth_motion_v23"
        const val KEY_LAST_USER_ID = "last_user_id"
        const val KEY_WEEK_GUIDE = "week_guide_set"
        const val KEY_CLEAN_GUIDE_2 = "clean_guide_set_2"
        const val KEY_LINK_PAGE = "link_page"
        const val KEY_PROFILES_PULLED = "profiles_pulled"
        const val KEY_PROFILES_SYNCED = "profiles_synced"
        const val REFRESH_INTERVAL_MS = 2 * 60 * 1000L
        const val LIBRARIES_EVERY_MS = 60 * 60_000L
        const val TOKEN_MARGIN_MS = 2 * 60 * 1000L
        val AFTER_SIGN_IN_CHECKS_MS = listOf(3_000L, 8_000L, 15_000L, 30_000L, 60_000L, 120_000L)
        /** Waits between the applies after a profile change (each counted from the previous one). */
        val PROFILE_CHECKS_MS = listOf(1_500L, 4_000L, 10_000L, 30_000L)
    }
}

/** A Live TV playlist added for an assignment, and a hash of what it was added with. */
@kotlinx.serialization.Serializable
internal data class ManagedPlaylist(val playlistId: String, val fingerprint: String)
