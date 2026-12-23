package com.nuvio.tv.nachos

import android.content.Context
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Name, texts, pictures, genres and combined rating of titles known by their number ("movie:tmdb:603").
 *
 * They come from the Nachos server, a whole part of a list in one request; before, every title of a
 * list was a request to TMDB of its own, on every device, each time the list was opened. What came is
 * kept on this device. A server from before v30 can't do this: then TMDB is asked as before.
 */
@Singleton
class NachosTitleCards @Inject constructor(
    @ApplicationContext context: Context,
    private val account: Provider<NachosAccountManager>
) {
    private val store = NachosCardStore(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val memory = ConcurrentHashMap<String, MetaPreview>() // "he|movie:tmdb:603"
    private val old = ConcurrentHashMap.newKeySet<String>()
    /** Titles nobody has under this number, not asked for again in this run of the app. */
    private val missing = ConcurrentHashMap.newKeySet<String>()
    private val gate = Semaphore(3)
    @Volatile private var askTmdbUntil = 0L

    init {
        NachosFacts.ask = ::want
        scope.launch { delay(60_000); store.tidy(System.currentTimeMillis() - 90 * DAY) }
    }

    /** What is kept already of [titles], at once. */
    suspend fun kept(titles: List<String>, language: String): Map<String, MetaPreview> = withContext(Dispatchers.IO) { known(titles, language) }

    /** These titles; the ones that aren't known are asked for. */
    suspend fun of(titles: List<String>, language: String): Map<String, MetaPreview> {
        var last: Map<String, MetaPreview> = emptyMap()
        inParts(titles, language).collect { last = it }
        return last
    }

    /** The same as it comes: what is kept at once, then each part of the list. [titles] in the order they are shown. */
    fun inParts(titles: List<String>, language: String): Flow<Map<String, MetaPreview>> = channelFlow {
        val wanted = titles.distinct()
        val have = HashMap(known(wanted, language))
        val todo = wanted.filter { it !in have && "$language|$it" !in missing }
        /** What is known up to the first title still on its way, so nothing moves aside for a title that comes later. */
        fun from(open: List<String>): Map<String, MetaPreview> {
            val until = open.firstOrNull()?.let(wanted::indexOf) ?: wanted.size
            return wanted.subList(0, until).mapNotNull { t -> have[t]?.let { t to it } }.toMap()
        }
        from(todo).let { if (todo.isEmpty() || it.isNotEmpty()) send(it) }
        if (todo.isEmpty()) { renew(wanted, language); return@channelFlow }
        // The first part is small, so what is on the screen comes first.
        val parts = listOf(todo.take(FIRST)) + todo.drop(FIRST).chunked(AT_ONCE)
        coroutineScope {
            val coming = parts.filter { it.isNotEmpty() }.map { part -> part to async { gate.withPermit { fetch(part, language) } } }
            var open = todo
            for ((part, answer) in coming) {
                have.putAll(answer.await())
                open = open.drop(part.size)
                send(from(open))
            }
        }
        renew(wanted, language)
    }.flowOn(Dispatchers.IO)

    private fun known(titles: List<String>, language: String): Map<String, MetaPreview> {
        val out = HashMap<String, MetaPreview>()
        val ask = titles.filter { t -> memory["$language|$t"]?.let { out[t] = it } == null }
        val now = System.currentTimeMillis()
        val facts = HashMap<String, NachosFacts.Known>()
        store.read(language, ask).forEach { (title, kept) ->
            val j = runCatching { JSONObject(kept.json) }.getOrNull() ?: return@forEach
            val card = preview(j, language) ?: return@forEach
            if (now - kept.at > FRESH) old += "$language|$title"
            memory["$language|$title"] = card
            facts[title] = NachosFacts.Known.Yes(fact(j, kept.at))
            out[title] = card
        }
        NachosFacts.set(facts)
        return out
    }

    /** What is getting old is shown, and read again meanwhile. */
    private fun renew(titles: List<String>, language: String) {
        val list = titles.filter { old.remove("$language|$it") }.take(300)
        if (list.isNotEmpty()) scope.launch { list.chunked(AT_ONCE).forEach { gate.withPermit { fetch(it, language) } } }
    }

    private suspend fun fetch(titles: List<String>, language: String): Map<String, MetaPreview> {
        val out = HashMap<String, MetaPreview>()
        var left = titles.filter(TITLE::matches)
        // Twice at most: the server answers with what it could read in time, and names what comes "later".
        for (round in 0..1) {
            if (left.isEmpty()) return out
            val answer = askServer(left, language, onlyRating = false) ?: break
            out += take(answer, language)
            strings(answer.optJSONArray("missing")).forEach { missing += "$language|$it" }
            left = strings(answer.optJSONArray("later"))
        }
        if (left.isEmpty()) return out
        nachosPickedTitles(left.map { it.startsWith("series") to it.substringAfterLast(':').toInt() }, language).forEach { m ->
            val title = "${NachosIds.kind(m.rawType)}:${m.id}"
            memory["$language|$title"] = m
            out[title] = m
        }
        return out
    }

    /** Null: this server can't, or can't be reached; not tried again for a while. */
    private suspend fun askServer(titles: List<String>, language: String, onlyRating: Boolean): JSONObject? {
        if (System.currentTimeMillis() < askTmdbUntil) return null
        return try {
            account.get().cards(titles, language, onlyRating)?.let(::JSONObject)?.takeIf { it.has("cards") }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val lasting = (e as? NachosAccountException)?.reason == NachosAccountException.Reason.FAILED
            askTmdbUntil = System.currentTimeMillis() + if (lasting) 10 * 60_000L else 20_000L
            null
        }
    }

    private fun take(answer: JSONObject, language: String): Map<String, MetaPreview> {
        val cards = answer.optJSONArray("cards") ?: return emptyMap()
        val now = System.currentTimeMillis()
        val out = HashMap<String, MetaPreview>(); val keep = HashMap<String, String>(); val facts = HashMap<String, NachosFacts.Known>()
        for (i in 0 until cards.length()) {
            val j = cards.optJSONObject(i) ?: continue
            val title = j.optString("title")
            val card = preview(j, language) ?: continue
            out[title] = card; keep[title] = j.toString(); facts[title] = NachosFacts.Known.Yes(fact(j, now))
            card.imdbId?.let { NachosIds.learn(title.substringBefore(':'), it, title.substringAfterLast(':').toInt()) }
            memory["$language|$title"] = card
            old -= "$language|$title"
        }
        if (memory.size > 5_000) memory.clear()
        store.write(language, keep, now)
        NachosFacts.set(facts)
        return out
    }

    // ── what the posters on the screen need ──

    private val asked = ConcurrentHashMap<String, Boolean>()
    private val lastTry = ConcurrentHashMap<String, Long>()
    @Volatile private var waiting = false

    private fun want(title: String, complete: Boolean) {
        val now = System.currentTimeMillis()
        // (A server that couldn't say isn't asked about the same title at every drawing.)
        val key = "$title|$complete"
        if (now - (lastTry[key] ?: 0L) < 10 * 60_000L) return
        lastTry[key] = now
        asked.merge(title, complete) { a, b -> a || b }
        if (waiting) return
        waiting = true
        scope.launch {
            // Everything a screen draws in one moment is one question.
            delay(60)
            waiting = false
            val all = HashMap(asked)
            all.keys.forEach { asked.remove(it) }
            runCatching { facts(all) }.onFailure { if (it is CancellationException) throw it; NachosFacts.set(all.mapValues { NachosFacts.Known.Nobody }) }
        }
    }

    private suspend fun facts(wanted: Map<String, Boolean>) = coroutineScope {
        val language = nachosAppLanguage()
        val now = System.currentTimeMillis()
        val found = HashMap<String, NachosFacts.Known>()
        val stale = ArrayList<String>()
        fun use(kept: Map<String, NachosCardStore.Kept>) = kept.forEach { (title, k) ->
            val fact = runCatching { fact(JSONObject(k.json), k.at) }.getOrNull() ?: return@forEach
            if (wanted[title] == true && !fact.complete) return@forEach
            found[title] = NachosFacts.Known.Yes(fact)
            if (now - k.at > FRESH) stale += title
        }
        use(store.read(language, wanted.keys))
        use(store.read(RATING, wanted.keys - found.keys))
        NachosFacts.set(found)
        val todo = wanted.filterKeys { it !in found }
        val whole = todo.filterValues { it }.keys.toList(); val light = todo.filterValues { !it }.keys.toList() + stale.take(100)
        val came = ConcurrentHashMap.newKeySet<String>()
        (whole.chunked(AT_ONCE).map { part -> async { gate.withPermit { came += fetch(part, language).keys } } } +
            light.chunked(300).map { part -> async { gate.withPermit { ratings(part, language, came) } } }).awaitAll()
        NachosFacts.set((todo.keys - came).associateWith { NachosFacts.Known.Nobody })
    }

    private suspend fun ratings(titles: List<String>, language: String, came: MutableSet<String>) {
        val answer = askServer(titles, language, onlyRating = true) ?: return
        val cards = answer.optJSONArray("cards") ?: return
        val now = System.currentTimeMillis()
        val keep = HashMap<String, String>(); val facts = HashMap<String, NachosFacts.Known>()
        for (i in 0 until cards.length()) {
            val j = cards.optJSONObject(i) ?: continue
            val title = j.optString("title")
            keep[title] = j.toString(); facts[title] = NachosFacts.Known.Yes(fact(j, now)); came += title
        }
        store.write(RATING, keep, now)
        NachosFacts.set(facts)
    }

    internal companion object {
        private const val DAY = 24 * 3_600_000L
        private const val FRESH = 7 * DAY
        private const val FIRST = 24
        private const val AT_ONCE = 50
        private const val RATING = "rating"
        private val TITLE = Regex("^(movie|series):tmdb:\\d{1,9}$")

        private fun strings(a: JSONArray?): List<String> = (0 until (a?.length() ?: 0)).map { a!!.optString(it) }
        private fun JSONObject.text(name: String): String? = if (isNull(name)) null else optString(name).ifEmpty { null }
        private fun JSONObject.number(name: String): Double? = if (isNull(name)) null else optDouble(name).takeIf { !it.isNaN() }

        fun fact(j: JSONObject, at: Long) = NachosFacts.Fact(
            rating = j.number("rating"), votes = j.number("votes")?.toInt(),
            genres = j.optJSONArray("genres")?.let { g -> (0 until g.length()).map(g::optInt) }.orEmpty(),
            released = j.text("date"), at = at, complete = j.has("genres")
        )

        /** One card of the server's answer. Null when it isn't one. */
        fun preview(j: JSONObject, language: String): MetaPreview? {
            val (kind, _, number) = j.optString("title").split(':').takeIf { it.size == 3 } ?: return null
            val name = j.text("name") ?: return null
            val series = kind == "series"
            val image = "https://image.tmdb.org/t/p/"
            return MetaPreview(
                id = "tmdb:$number", type = if (series) ContentType.SERIES else ContentType.MOVIE, rawType = if (series) "series" else "movie", name = name,
                poster = j.text("poster")?.let { image + "w500" + it }, posterShape = PosterShape.POSTER, background = j.text("backdrop")?.let { image + "w1280" + it },
                logo = j.text("logo")?.let { image + "w500" + it }, description = j.text("overview"), releaseInfo = j.text("date")?.take(4), released = j.text("date"),
                imdbRating = j.number("score")?.toFloat(), voteCount = j.number("votes")?.toInt(), imdbId = j.text("imdb"),
                genres = NachosGenres.names(j.optJSONArray("genres")?.let { g -> (0 until g.length()).map(g::optInt) }, language == "he"),
                runtime = j.number("runtime")?.toInt()?.takeIf { it > 0 }?.toString()
            )
        }
    }
}
