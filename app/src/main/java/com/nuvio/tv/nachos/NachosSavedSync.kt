package com.nuvio.tv.nachos

import android.content.Context
import com.nuvio.tv.core.tracking.TrackingListStatus
import com.nuvio.tv.data.local.LibraryPreferences
import com.nuvio.tv.domain.model.LibrarySyncState
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.model.SavedLibraryItem
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import org.json.JSONArray
import org.json.JSONObject

/** One saved title as the devices tell each other (see CONTRACT-v29, section 5). */
data class NachosSavedItem(val key: String, val saved: Boolean, val at: Long, val name: String? = null, val poster: String? = null) {
    val series: Boolean get() = key.startsWith("series:")
    /** This TV's id for it when it has none of its own: "tmdb:603" or "tt0133093". */
    val id: String get() = if (key.contains(":imdb:")) key.substringAfterLast(':') else "tmdb:" + key.substringAfterLast(':')

    fun toJson(): JSONObject = JSONObject().put("item", key).put("saved", saved).put("at", at).apply {
        val meta = JSONObject()
        name?.takeIf { it.isNotBlank() }?.let { meta.put("name", it.take(200)) }
        poster?.takeIf { NachosHistoryRules.isPublicPicture(it) }?.let { meta.put("poster", it) }
        if (meta.length() > 0) put("meta", meta)
    }

    companion object {
        private val KEY = Regex("^(movie|series):(tmdb:\\d{1,10}|imdb:tt\\d{5,10})$")
        fun fromJson(j: JSONObject): NachosSavedItem? {
            val key = j.optString("item").takeIf(KEY::matches) ?: return null
            val meta = j.optJSONObject("meta")
            return NachosSavedItem(key, j.optBoolean("saved"), j.optLong("at"),
                meta?.optString("name")?.takeIf { it.isNotBlank() }, meta?.optString("poster")?.takeIf { it.isNotBlank() })
        }
    }
}

/** The rules of the shared list that need no network or storage. */
object NachosSavedRules {
    /**
     * What changed on this TV since the backend last heard from it. [known]: what the backend is known
     * to have, title → (saved, when). A title counts as taken off only when the person took it off here
     * (the store keeps that): a store that is empty for another reason never empties the other devices.
     */
    fun changes(state: LibrarySyncState, known: Map<String, Pair<Boolean, Long>>, now: Long, keyOf: (type: String, id: String) -> String?): List<NachosSavedItem> {
        val here = LinkedHashMap<String, SavedLibraryItem>()
        state.items.forEach { item -> keyOf(item.type, item.id)?.let { here.putIfAbsent(it, item) } }
        val out = ArrayList<NachosSavedItem>()
        here.forEach { (key, item) ->
            val before = known[key]
            if (before?.first == true) return@forEach
            // Saved again after it was taken off: later than that, whatever the entry's own date says.
            val at = maxOf(item.addedAt.takeIf { it > 0 } ?: now, (before?.second ?: 0L) + 1)
            out += NachosSavedItem(key, true, at, item.name, item.poster)
        }
        state.pendingDeleteKeys.mapNotNull { keyOf(it.contentType, it.contentId) }.distinct().forEach { key ->
            val before = known[key]
            if (key !in here && before?.first == true) out += NachosSavedItem(key, false, maxOf(now, before.second + 1))
        }
        return out
    }
}

/** Keeps a profile's saved titles the same on all of the account's devices. Run by [NachosHistorySync]. */
@Singleton
class NachosSavedSync @Inject constructor(
    @ApplicationContext private val context: Context,
    private val account: NachosAccountManager,
    private val library: LibraryPreferences
) {
    /** This TV's ids of saved titles whose shared name isn't known yet. */
    suspend fun unknown(profileId: Int): List<Pair<String, String>> =
        library.getSyncState(profileId).items.filter { NachosIds.title(it.type, it.id) == null }.map { it.type to it.id }

    suspend fun sync(profileId: Int, user: String) {
        val file = File(context.filesDir, "nachos_saved_$profileId.json")
        val j = runCatching { JSONObject(file.readText()) }.getOrNull()?.takeIf { it.optString("user") == user }
        var cursor = j?.optLong("cursor") ?: 0L
        val known = HashMap<String, Pair<Boolean, Long>>()
        j?.optJSONObject("known")?.let { k -> k.keys().forEach { key -> k.optJSONArray(key)?.let { known[key] = (it.optInt(0) == 1) to it.optLong(1) } } }
        val state = library.getSyncState(profileId)
        if (state.items.isEmpty() && state.pendingDeleteKeys.isEmpty() && cursor > 0) { cursor = 0; known.clear() } // set up again: fetch everything

        val waiting = ArrayDeque(NachosSavedRules.changes(state, known, System.currentTimeMillis(), NachosIds::title))
        var more = true
        while (more || waiting.isNotEmpty()) {
            val part = ArrayList<NachosSavedItem>()
            while (part.size < 200 && waiting.isNotEmpty()) part += waiting.removeFirst()
            val answer = account.savedSync(profileId, cursor, JSONArray(part.map { it.toJson() }).toString()) ?: return
            part.forEach { known[it.key] = it.saved to it.at }
            val result = JSONObject(answer)
            val items = result.optJSONArray("items") ?: JSONArray()
            val received = (0 until items.length()).mapNotNull { i -> items.optJSONObject(i)?.let(NachosSavedItem::fromJson) }
            take(profileId, received)
            received.forEach { known[it.key] = it.saved to it.at }
            cursor = result.optLong("cursor", cursor)
            more = result.optBoolean("more")
            val text = JSONObject().put("user", user).put("cursor", cursor)
                .put("known", JSONObject().apply { known.forEach { (k, v) -> put(k, JSONArray().put(if (v.first) 1 else 0).put(v.second)) } }).toString()
            val next = File(file.path + ".part")
            next.writeText(text)
            if (!next.renameTo(file)) { file.writeText(text); next.delete() }
        }
    }

    private suspend fun take(profileId: Int, items: List<NachosSavedItem>) {
        if (items.isEmpty()) return
        val here = library.getSyncState(profileId).items
        for (item in items) {
            val mine = here.filter { NachosIds.title(it.type, it.id) == item.key || it.id == item.id && (it.type == "series") == item.series }
            if (!item.saved) mine.forEach { library.removeItem(it.id, it.type, profileId) }
            else if (mine.isEmpty()) {
                library.addItem(SavedLibraryItem(
                    id = item.id, type = if (item.series) "series" else "movie", name = item.name.orEmpty(), poster = NachosHistoryRules.picture(item.poster),
                    posterShape = PosterShape.POSTER, background = null, description = null, releaseInfo = null, imdbRating = null, genres = emptyList(), addonBaseUrl = null,
                    addedAt = item.at, status = TrackingListStatus.PLAN_TO_WATCH, statusUpdatedAt = item.at
                ), profileId)
            }
        }
    }

    /** Titles that came without a name or a picture. */
    suspend fun nameless(profileId: Int): List<SavedLibraryItem> =
        library.getSyncState(profileId).items.filter { it.name.isBlank() || it.poster == null }

    suspend fun fill(profileId: Int, item: SavedLibraryItem) = library.fillDisplay(item, profileId)
}
