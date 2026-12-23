package com.nuvio.tv.nachos

import android.content.Context
import android.util.Log
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.tmdb.TmdbMetadataService
import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.data.local.WatchProgressPreferences
import com.nuvio.tv.data.local.WatchedItemsPreferences
import com.nuvio.tv.data.mediaserver.ServerCatalog
import com.nuvio.tv.data.mediaserver.ServerItemRef
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.domain.model.WatchedItem
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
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
    private val library: com.nuvio.tv.data.local.LibraryPreferences,
    private val tmdb: TmdbService,
    private val servers: dagger.Lazy<ServerCatalog>,
    private val details: TmdbMetadataService,
    private val saved: NachosSavedSync,
    private val settings: dagger.Lazy<NachosSettings>
) {
    private class State(
        var user: String = "",
        var cursor: Long = 0,
        /** What the backend is known to have: shared key → when progress, when watched. */
        val seen: MutableMap<String, Pair<Long, Long>> = HashMap(),
        /** Removals the person made that haven't been sent yet. */
        val removed: MutableMap<String, NachosHistoryItem> = LinkedHashMap(),
        /** Removals of titles whose shared name wasn't known at that moment. */
        val removedUnknown: MutableList<Removal> = ArrayList()
    )

    private data class Removal(val type: String, val id: String, val season: Int?, val episode: Int?, val at: Long, val unwatched: Boolean)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val wake = Channel<Unit>(1, BufferOverflow.DROP_OLDEST)
    private var loop: Job? = null
    /** Ids TMDB couldn't be asked about or didn't know, and when. */
    private val notFound = ConcurrentHashMap<String, Long>()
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
                merge(progress.allRawProgress, watched.allItems, library.libraryItems, profiles.activeProfileId, settings.get().changes).drop(1).collect { wake.trySend(Unit) }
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
                val removal = Removal(type, id, season, episode, now, unwatched)
                // Not looked up now: the person is waiting for the title to go.
                if (NachosIds.title(type, id) == null) state.removedUnknown += removal else state.keep(removal)
            }
            save(profileId, state)
        }
        wake.trySend(Unit)
    }

    private fun State.keep(r: Removal) {
        val key = NachosIds.title(r.type, r.id)?.let { NachosHistoryRules.key(it, r.season, r.episode) } ?: return
        val item = NachosHistoryItem(key = key, progressAt = r.at, watched = false, watchedAt = r.at.takeIf { r.unwatched })
        removed[key] = removed[key]?.let { NachosHistoryRules.join(it, item) } ?: item
    }

    /**
     * First everything that is known goes both ways, at once. Titles whose TMDB number has to be looked
     * up come after, newest first and a few at a time, each part sent as soon as it's known: one title
     * nobody knows, or a slow server, used to hold back the whole history, and leaving the app before the
     * last lookup lost all of them.
     */
    private suspend fun sync(profileId: Int) {
        val user = account.signedInUserId() ?: return
        exchange(profileId, user)
        // An older backend keeps no settings yet; nothing else waits for them.
        try { settings.get().sync(profileId, user) } catch (e: CancellationException) { throw e } catch (e: Exception) { Log.w(TAG, "Settings not synced: ${e.javaClass.simpleName}") }
        val unknown = unknown(profileId)
        for (part in unknown.chunked(LOOK_UP_AT_ONCE)) {
            if (profiles.activeProfileId.value != profileId) return
            val found = coroutineScope { part.map { (type, id) -> async { withTimeoutOrNull(LOOK_UP_MS) { titleFor(type, id) } } }.awaitAll() }
            if (found.any { it != null }) exchange(profileId, user)
        }
        fillNames(profileId)
    }

    /** Sends what this TV knows and fetches what is new, right now: before the backend is asked something about the profile. */
    suspend fun now(profileId: Int) {
        val user = account.signedInUserId() ?: return
        try {
            withTimeoutOrNull(LOOK_UP_MS) { exchange(profileId, user) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "History not synced: ${e.javaClass.simpleName}")
        }
    }

    /** This TV's titles whose shared name isn't known, the last watched first. */
    private suspend fun unknown(profileId: Int): List<Pair<String, String>> {
        val now = android.os.SystemClock.elapsedRealtime()
        val times = LinkedHashMap<Pair<String, String>, Long>()
        fun add(type: String, id: String, at: Long) {
            val kind = NachosIds.kind(type) ?: return
            if (NachosIds.title(kind, id) != null || notFound["$kind|$id"]?.let { now - it < ASK_AGAIN_MS } == true) return
            times[kind to id] = maxOf(times[kind to id] ?: 0L, at)
        }
        progress.getAllRawEntries(profileId).values.forEach { add(it.contentType, it.contentId, it.lastWatched) }
        watched.getAllItems(profileId).forEach { add(it.contentType, it.contentId, it.watchedAt) }
        mutex.withLock { load(profileId) }.removedUnknown.forEach { add(it.type, it.id, it.at) }
        saved.unknown(profileId).forEach { (type, id) -> add(type, id, 0L) }
        return times.entries.sortedByDescending { it.value }.map { it.key }
    }

    /**
     * A title watched on an iPhone comes as its TMDB number and a position. Without a name and a picture
     * Continue Watching has nothing to show and left it out, which looked as if nothing had been synced.
     */
    private suspend fun fillNames(profileId: Int) {
        val language = nachosAppLanguage()
        suspend fun about(type: String, id: String) = NachosIds.title(type, id)?.takeIf { it.contains(":tmdb:") }?.let { title ->
            withTimeoutOrNull(LOOK_UP_MS) {
                details.fetchEnrichment(title.substringAfterLast(':'), if (title.startsWith("series:")) ContentType.SERIES else ContentType.MOVIE, language)
            }
        }
        val bare = progress.getAllRawEntries(profileId).filterValues { it.name.isBlank() || it.poster == null && it.backdrop == null }
        for (part in bare.entries.sortedByDescending { it.value.lastWatched }.groupBy { it.value.contentType to it.value.contentId }.entries.take(FILL_AT_MOST).chunked(LOOK_UP_AT_ONCE / 5)) {
            val filled = coroutineScope {
                part.map { (title, entries) ->
                    async {
                        val d = about(title.first, title.second) ?: return@async emptyList()
                        entries.map { (key, p) -> key to p.copy(name = p.name.ifBlank { d.localizedTitle.orEmpty() }, poster = p.poster ?: d.poster, backdrop = p.backdrop ?: d.backdrop, logo = p.logo ?: d.logo) }
                    }
                }.awaitAll().flatten().toMap()
            }
            progress.fillDisplay(filled.filterValues { it.name.isNotBlank() || it.poster != null }, profileId)
        }
        for (item in saved.nameless(profileId).take(FILL_AT_MOST)) {
            val d = about(item.type, item.id) ?: continue
            saved.fill(profileId, item.copy(
                name = item.name.ifBlank { d.localizedTitle.orEmpty() }, poster = item.poster ?: d.poster, background = d.backdrop, logo = d.logo,
                description = d.description, releaseInfo = d.releaseInfo, imdbRating = d.rating?.toFloat(), genres = d.genres
            ))
        }
    }

    private suspend fun exchange(profileId: Int, user: String) = mutex.withLock {
        loadIds()
        saveIds()
        exchangeHistory(profileId, user)
        // An older backend has no saved titles yet; the history doesn't wait for them.
        try { saved.sync(profileId, user) } catch (e: CancellationException) { throw e } catch (e: Exception) { Log.w(TAG, "Saved titles not synced: ${e.javaClass.simpleName}") }
    }

    private suspend fun exchangeHistory(profileId: Int, user: String) {
        val state = load(profileId)
        if (state.user != user) {
            // Another account on this TV: nothing known about the last one counts.
            if (state.user.isNotEmpty()) { state.cursor = 0; state.seen.clear(); state.removed.clear(); state.removedUnknown.clear() }
            state.user = user
        }
        state.removedUnknown.removeAll { r -> (NachosIds.title(r.type, r.id) != null).also { if (it) state.keep(r) } }
        val localProgress = progress.getAllRawEntries(profileId)
        val localWatched = watched.getAllItems(profileId)
        if (localProgress.isEmpty() && localWatched.isEmpty() && state.removed.isEmpty() && state.cursor > 0) {
            // The stores were emptied (the app was set up again): everything is fetched once more.
            state.cursor = 0; state.seen.clear()
        }

        val here = LinkedHashMap<String, NachosHistoryItem>()
        fun add(item: NachosHistoryItem?) { if (item != null) here[item.key] = here[item.key]?.let { NachosHistoryRules.join(it, item) } ?: item }
        for (p in localProgress.values) {
            val title = NachosIds.title(p.contentType, p.contentId) ?: continue
            add(NachosHistoryRules.key(title, p.season, p.episode)?.let { NachosHistoryRules.ofProgress(it, p) })
        }
        for (w in localWatched) {
            val title = NachosIds.title(w.contentType, w.contentId) ?: continue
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
            val answer = account.watchSync(profileId, state.cursor, JSONArray(part.map { it.toJson() }).toString()) ?: return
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
    }

    /** What other devices did, into this TV's own stores. */
    private suspend fun take(profileId: Int, items: List<NachosHistoryItem>) {
        val localProgress = progress.getAllRawEntries(profileId)
        val localWatched = watched.getAllItems(profileId)
        // The names this TV already uses for each title, so an entry is updated and not added twice.
        val names = HashMap<String, MutableSet<String>>()
        localProgress.values.forEach { p -> NachosIds.title(p.contentType, p.contentId)?.let { names.getOrPut(it) { LinkedHashSet() } += p.contentId } }
        localWatched.forEach { w -> NachosIds.title(w.contentType, w.contentId)?.let { names.getOrPut(it) { LinkedHashSet() } += w.contentId } }

        // Titles that are new here get the IMDb id where there is one: the add-ons that list a show's
        // episodes (and so tell which comes next) know titles only by it.
        val unnamed = items.filter { (it.progressAt ?: 0L) > 0 && !it.removesProgress && it.title.contains(":tmdb:") && it.title !in names }
            .sortedByDescending { it.progressAt }.map { it.title }.distinct().take(NAMES_AT_ONCE)
        val imdb = unnamed.chunked(LOOK_UP_AT_ONCE).flatMap { part ->
            coroutineScope {
                part.map { title ->
                    async { withTimeoutOrNull(LOOK_UP_MS) { tmdb.tmdbToImdb(title.substringAfterLast(':').toInt(), title.substringBefore(':')) }?.takeIf { it.startsWith("tt") }?.let { title to it } }
                }.awaitAll().filterNotNull()
            }
        }.toMap()

        val save = LinkedHashMap<String, WatchProgress>()
        val drop = ArrayList<String>()
        val mark = ArrayList<WatchedItem>()
        val unmark = ArrayList<Triple<String, Int?, Int?>>()
        val watchedHere = localWatched.associateBy { Triple(it.contentId, it.season, it.episode) }
        for (item in items) {
            val own = "tmdb:" + item.title.substringAfterLast(':')
            val new = if (item.title.contains(":imdb:")) item.title.substringAfterLast(':') else imdb[item.title] ?: own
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
        j.optJSONArray("removedUnknown")?.let { r ->
            (0 until r.length()).mapNotNull(r::optJSONObject).forEach { o ->
                state.removedUnknown += Removal(o.optString("type"), o.optString("id"), o.optInt("season", -1).takeIf { it >= 0 }, o.optInt("episode", -1).takeIf { it >= 0 }, o.optLong("at"), o.optBoolean("unwatched"))
            }
        }
        return state
    }

    private fun save(profileId: Int, state: State) {
        val j = JSONObject().put("user", state.user).put("cursor", state.cursor)
            .put("seen", JSONObject().apply { state.seen.forEach { (k, v) -> put(k, JSONArray().put(v.first).put(v.second)) } })
            .put("removed", JSONArray().apply { state.removed.values.forEach { put(it.toJson()) } })
            .put("removedUnknown", JSONArray().apply {
                state.removedUnknown.takeLast(500).forEach { put(JSONObject().put("type", it.type).put("id", it.id).put("season", it.season ?: -1).put("episode", it.episode ?: -1).put("at", it.at).put("unwatched", it.unwatched)) }
            })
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
        private const val NAMES_AT_ONCE = 60
        private const val LOOK_UP_AT_ONCE = 20
        private const val LOOK_UP_MS = 8_000L
        private const val FILL_AT_MOST = 60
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
