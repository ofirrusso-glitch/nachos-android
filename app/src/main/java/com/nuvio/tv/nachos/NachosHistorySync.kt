package com.nuvio.tv.nachos

import android.content.Context
import android.util.Log
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.data.local.WatchProgressPreferences
import com.nuvio.tv.data.local.WatchedItemsPreferences
import com.nuvio.tv.data.mediaserver.ServerCatalog
import com.nuvio.tv.data.mediaserver.ServerItemRef
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.domain.model.WatchedItem
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * Keeps what a profile watched the same on all of the account's devices. The backend's copy is the one
 * everybody agrees with; this TV's own stores stay what the screens read, so everything works
 * without a connection and catches up afterwards.
 *
 * What is newer here than what the backend is known to have is sent; what is newer there is taken over,
 * by the time it was watched. Something is only told to be removed when the person removed it: a store
 * that is empty for another reason (the app's data was cleared, another source was chosen) never
 * empties the other devices.
 */
@Singleton
class NachosHistorySync @Inject constructor(
    @ApplicationContext private val context: Context,
    private val account: NachosAccountManager,
    private val profiles: ProfileManager,
    private val progress: WatchProgressPreferences,
    private val watched: WatchedItemsPreferences,
    private val tmdb: TmdbService,
    private val servers: dagger.Lazy<ServerCatalog>
) {
    private class State(
        var user: String = "",
        var cursor: Long = 0,
        /** What the backend is known to have: shared key → when progress, when watched. */
        val seen: MutableMap<String, Pair<Long, Long>> = HashMap(),
        /** Removals the person made that haven't been sent yet. */
        val removed: MutableMap<String, NachosHistoryItem> = LinkedHashMap()
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val wake = Channel<Unit>(1, BufferOverflow.DROP_OLDEST)
    private var loop: Job? = null
    /** Ids TMDB couldn't be asked about or didn't know, and when. */
    private val notFound = HashMap<String, Long>()
    private var idsLoaded = false
    private var savedIds = 0

    init { instance = this }

    /** When the app comes to the front. */
    @OptIn(FlowPreview::class)
    fun onForeground() {
        wake.trySend(Unit)
        if (loop?.isActive == true) return
        loop = scope.launch {
            launch {
                // Something was watched, marked or removed on this TV, or the profile changed.
                merge(progress.allRawProgress, watched.allItems, profiles.activeProfileId).drop(1).collect { wake.trySend(Unit) }
            }
            while (isActive) {
                withTimeoutOrNull(EVERY_MS) { wake.receive() }
                delay(GATHER_MS)
                wake.tryReceive()
                try {
                    sync(profiles.activeProfileId.value)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Not reachable, or the backend is older than v28: kept here and tried again.
                    Log.w(TAG, "History not synced: ${e.javaClass.simpleName}")
                    delay(AFTER_FAILURE_MS)
                }
                delay(AT_MOST_EVERY_MS)
            }
        }
    }

    /**
     * The person took something out of Continue Watching ([unwatched] false) or out of the history.
     * [entries]: this TV's names of what goes, each with its season and episode.
     */
    suspend fun removed(profileId: Int, type: String, entries: List<Triple<String, Int?, Int?>>, unwatched: Boolean) {
        val now = System.currentTimeMillis()
        mutex.withLock {
            loadIds()
            val state = load(profileId)
            for ((id, season, episode) in entries.distinct()) {
                val title = titleFor(type, id) ?: continue
                val key = NachosHistoryRules.key(title, season, episode) ?: continue
                val before = state.removed[key]
                val item = NachosHistoryItem(key = key, progressAt = now, watched = false, watchedAt = now.takeIf { unwatched })
                state.removed[key] = before?.let { NachosHistoryRules.join(it, item) } ?: item
            }
            save(profileId, state)
        }
        wake.trySend(Unit)
    }

    private suspend fun sync(profileId: Int) = mutex.withLock {
        val user = account.signedInUserId() ?: return@withLock
        loadIds()
        val state = load(profileId)
        if (state.user != user) {
            // Another account on this TV: nothing known about the last one counts.
            if (state.user.isNotEmpty()) { state.cursor = 0; state.seen.clear(); state.removed.clear() }
            state.user = user
        }
        val localProgress = progress.getAllRawEntries(profileId)
        val localWatched = watched.getAllItems(profileId)
        if (localProgress.isEmpty() && localWatched.isEmpty() && state.removed.isEmpty() && state.cursor > 0) {
            // The stores were emptied (the app was set up again): everything is fetched once more.
            state.cursor = 0; state.seen.clear()
        }

        val here = LinkedHashMap<String, NachosHistoryItem>()
        fun add(item: NachosHistoryItem?) { if (item != null) here[item.key] = here[item.key]?.let { NachosHistoryRules.join(it, item) } ?: item }
        for (p in localProgress.values) {
            val title = titleFor(p.contentType, p.contentId) ?: continue
            add(NachosHistoryRules.key(title, p.season, p.episode)?.let { NachosHistoryRules.ofProgress(it, p) })
        }
        for (w in localWatched) {
            val title = titleFor(w.contentType, w.contentId) ?: continue
            add(NachosHistoryRules.key(title, w.season, w.episode)?.let { NachosHistoryRules.ofWatched(it, w) })
        }
        val news = LinkedHashMap<String, NachosHistoryItem>()
        here.values.forEach { item -> NachosHistoryRules.news(item, state.seen[item.key])?.let { news[it.key] = it } }
        // Removed, and then watched again before it was sent: the later of the two, part by part.
        state.removed.values.forEach { r -> news[r.key] = news[r.key]?.let { NachosHistoryRules.join(it, r) } ?: r }

        val waiting = ArrayDeque(news.values.toList())
        var more = true
        while (more || waiting.isNotEmpty()) {
            val part = ArrayList<NachosHistoryItem>()
            while (part.size < SEND_AT_ONCE && waiting.isNotEmpty()) part += waiting.removeFirst()
            val answer = account.watchSync(profileId, state.cursor, JSONArray(part.map { it.toJson() }).toString()) ?: return@withLock
            part.forEach { item ->
                val before = state.seen[item.key]
                state.seen[item.key] = maxOf(before?.first ?: 0, item.progressAt ?: 0) to maxOf(before?.second ?: 0, item.watchedAt ?: 0)
                state.removed.remove(item.key)
            }
            val result = JSONObject(answer)
            val items = result.optJSONArray("items") ?: JSONArray()
            val received = (0 until items.length()).mapNotNull { i -> items.optJSONObject(i)?.let(NachosHistoryItem::fromJson) }
            if (received.isNotEmpty()) take(profileId, received)
            received.forEach { state.seen[it.key] = (it.progressAt ?: 0L) to (it.watchedAt ?: 0L) }
            state.cursor = result.optLong("cursor", state.cursor)
            more = result.optBoolean("more")
            save(profileId, state)
        }
        saveIds()
    }

    /** What other devices did, into this TV's own stores. */
    private suspend fun take(profileId: Int, items: List<NachosHistoryItem>) {
        val localProgress = progress.getAllRawEntries(profileId)
        val localWatched = watched.getAllItems(profileId)
        // The names this TV already uses for each title, so an entry is updated and not added twice.
        val names = HashMap<String, MutableSet<String>>()
        localProgress.values.forEach { p -> NachosIds.title(p.contentType, p.contentId)?.let { names.getOrPut(it) { LinkedHashSet() } += p.contentId } }
        localWatched.forEach { w -> NachosIds.title(w.contentType, w.contentId)?.let { names.getOrPut(it) { LinkedHashSet() } += w.contentId } }

        val save = LinkedHashMap<String, WatchProgress>()
        val drop = ArrayList<String>()
        val mark = ArrayList<WatchedItem>()
        val unmark = ArrayList<Triple<String, Int?, Int?>>()
        val watchedHere = localWatched.associateBy { Triple(it.contentId, it.season, it.episode) }
        for (item in items) {
            val own = "tmdb:" + item.title.substringAfterLast(':')
            val new = if (item.title.contains(":imdb:")) item.title.substringAfterLast(':') else own
            val known = names[item.title].orEmpty()
            val type = if (item.series) "series" else "movie"
            fun entryKey(id: String) = if (item.series) "${id}_s${item.season}e${item.episode}" else id
            val withProgress = known.filter { entryKey(it) in localProgress }.ifEmpty { listOf(known.firstOrNull() ?: new) }
            for (id in withProgress) {
                val before = localProgress[entryKey(id)]
                when (val effect = NachosHistoryRules.onProgress(item, before)) {
                    NachosHistoryRules.Effect.Nothing -> Unit
                    NachosHistoryRules.Effect.Remove -> drop += entryKey(id)
                    is NachosHistoryRules.Effect.Save -> save[entryKey(id)] = (before ?: WatchProgress(
                        contentId = id, contentType = type, name = item.name.orEmpty(), poster = NachosHistoryRules.picture(item.poster),
                        backdrop = null, logo = null, videoId = if (item.series) "$id:${item.season}:${item.episode}" else id,
                        season = item.season, episode = item.episode, episodeTitle = null,
                        position = 0, duration = 0, lastWatched = 0
                    )).copy(position = effect.position, duration = effect.duration, lastWatched = effect.at, progressPercent = null)
                }
            }
            val at = item.watchedAt ?: continue
            val marked = known.filter { Triple(it, item.season, item.episode) in watchedHere }
            if (item.watched) {
                val id = marked.firstOrNull() ?: known.firstOrNull() ?: new
                val before = watchedHere[Triple(id, item.season, item.episode)]
                if (before == null || before.watchedAt < at) {
                    mark += before?.copy(watchedAt = at) ?: WatchedItem(id, type, item.name.orEmpty(), item.season, item.episode, at, NachosHistoryRules.picture(item.poster))
                }
            } else {
                marked.forEach { id -> val slot = Triple(id, item.season, item.episode); if (watchedHere.getValue(slot).watchedAt < at) unmark += slot }
            }
        }
        if (save.isNotEmpty() || drop.isNotEmpty()) progress.applyRemoteChanges(save, drop, lastSuccessfulPushMs = 0L, profileId = profileId)
        if (mark.isNotEmpty() || unmark.isNotEmpty()) watched.applyRemoteChanges(mark, unmark, profileId = profileId)
        // The other name of the newest ones, so they are found however the title is opened here.
        scope.launch {
            items.sortedByDescending { maxOf(it.progressAt ?: 0, it.watchedAt ?: 0) }.map { it.title }.distinct().take(NAMES_AT_ONCE).forEach { title ->
                if (title.contains(":tmdb:") && NachosIds.allNames(title.substringBefore(':'), "tmdb:" + title.substringAfterLast(':')).size < 2) {
                    runCatching { tmdb.tmdbToImdb(title.substringAfterLast(':').toInt(), title.substringBefore(':')) }
                }
            }
        }
    }

    /** "movie:tmdb:603" for one of this TV's ids; null when it can't be told (now). */
    private suspend fun titleFor(type: String, id: String): String? {
        NachosIds.title(type, id)?.let { return it }
        val kind = NachosIds.kind(type) ?: return null
        val slot = "$kind|$id"
        val now = android.os.SystemClock.elapsedRealtime()
        notFound[slot]?.let { if (now - it < ASK_AGAIN_MS) return null }
        val imdb = Regex("^tt\\d{5,10}$").find(id)?.value
        if (imdb != null) {
            val number = tmdb.imdbToTmdb(imdb, kind) // TmdbService tells NachosIds
            if (number != null) { NachosIds.learn(kind, imdb, number); return "$kind:tmdb:$number" }
            // Not known there, or no answer just now: asked again later, and not sent by its IMDb id,
            // which would make the same film appear twice on the other devices.
            notFound[slot] = now
            return null
        }
        ServerItemRef.parse(id)?.let { ref ->
            val ids = runCatching { servers.get().details(ref).externalIds }
                .onFailure { if (it is CancellationException) throw it }.getOrNull()
            val number = ids?.tmdb?.toInt() ?: ids?.imdb?.takeIf { it.startsWith("tt") }?.let { tmdb.imdbToTmdb(it, kind) }
            if (number != null) { NachosIds.learn(kind, id, number); return "$kind:tmdb:$number" }
        }
        notFound[slot] = now
        return null
    }

    // ───────────── storage ─────────────

    private fun file(profileId: Int) = File(context.filesDir, "nachos_history_$profileId.json")

    private fun load(profileId: Int): State {
        val j = runCatching { JSONObject(file(profileId).readText()) }.getOrNull() ?: return State()
        val state = State(user = j.optString("user"), cursor = j.optLong("cursor"))
        j.optJSONObject("seen")?.let { s -> s.keys().forEach { k -> s.optJSONArray(k)?.let { state.seen[k] = it.optLong(0) to it.optLong(1) } } }
        j.optJSONArray("removed")?.let { r -> (0 until r.length()).forEach { i -> r.optJSONObject(i)?.let(NachosHistoryItem::fromJson)?.let { state.removed[it.key] = it } } }
        return state
    }

    private fun save(profileId: Int, state: State) {
        val j = JSONObject().put("user", state.user).put("cursor", state.cursor)
            .put("seen", JSONObject().apply { state.seen.forEach { (k, v) -> put(k, JSONArray().put(v.first).put(v.second)) } })
            .put("removed", JSONArray().apply { state.removed.values.forEach { put(it.toJson()) } })
        write(file(profileId), j.toString())
    }

    private fun loadIds() {
        if (idsLoaded) return
        idsLoaded = true
        val j = runCatching { JSONObject(File(context.filesDir, IDS_FILE).readText()) }.getOrNull() ?: return
        NachosIds.load(j.keys().asSequence().associateWith { j.optString(it) })
        savedIds = j.length()
    }

    private fun saveIds() {
        val all = NachosIds.export()
        if (all.size == savedIds) return
        write(File(context.filesDir, IDS_FILE), JSONObject(all as Map<*, *>).toString())
        savedIds = all.size
    }

    /** Written next to it first, so a power cut never leaves half a file. */
    private fun write(file: File, text: String) {
        val part = File(file.path + ".part")
        part.writeText(text)
        if (!part.renameTo(file)) { file.writeText(text); part.delete() }
    }

    companion object {
        private const val TAG = "NachosHistory"
        private const val IDS_FILE = "nachos_ids.json"
        private const val SEND_AT_ONCE = 200
        private const val NAMES_AT_ONCE = 40
        private const val GATHER_MS = 3_000L
        private const val AT_MOST_EVERY_MS = 20_000L
        private const val AFTER_FAILURE_MS = 60_000L
        private const val ASK_AGAIN_MS = 30 * 60_000L
        private const val EVERY_MS = 3 * 60_000L

        @Volatile private var instance: NachosHistorySync? = null

        /** Called by the watch-progress repository, which is made before (and without) the account. */
        suspend fun tellRemoved(profileId: Int, type: String, entries: List<Triple<String, Int?, Int?>>, unwatched: Boolean) {
            try {
                instance?.removed(profileId, type, entries, unwatched)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Removal not kept: ${e.javaClass.simpleName}")
            }
        }
    }
}
