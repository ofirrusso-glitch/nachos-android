package com.nuvio.tv.nachos

import com.nuvio.tv.core.tracking.TrackingExternalIds
import com.nuvio.tv.data.mediaserver.ServerIndexEntry
import com.nuvio.tv.data.mediaserver.ServerMediaKind
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.LibrarySyncState
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.model.SavedLibraryItem
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.domain.model.WatchedItem
import java.time.LocalDate
import java.util.Base64
import kotlin.math.abs
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** v29. The search and poster cases are the ones every app checks itself against. */
class NachosV29Test {
    @get:Rule val folder = TemporaryFolder()

    @Before @After fun forget() = NachosIds.clearForTests()

    private fun cases(name: String) = JSONObject(javaClass.getResource("/nachos/$name")!!.readText())
    private fun JSONArray.objects() = (0 until length()).map(::getJSONObject)
    private fun JSONArray.strings() = (0 until length()).map(::getString)
    private fun series(kind: String) = kind == "series" || kind == "tv" || kind == "show"

    // ── Search ──
    @Test fun sameSearchSameResultsOnEveryDevice() {
        val all = cases("search-cases.json")
        val library = all.getJSONArray("library").objects().map { t ->
            NachosSearchRules.Title(t.getString("key"), series(t.getString("kind")), t.getJSONArray("names").strings(),
                t.optLong("tmdb").takeIf { it > 0 }, null, t.optInt("year").takeIf { it > 0 })
        }
        val list = all.getJSONArray("cases").objects()
        assertTrue(list.size >= 5)
        list.forEach { c ->
            val hits = c.optJSONArray("tmdb")?.objects().orEmpty().map { h ->
                NachosSearchRules.Hit(h.getLong("id"), series(h.getString("kind")), h.getJSONArray("names").strings(), h.optInt("year").takeIf { it > 0 })
            }
            assertEquals(c.getString("query"), c.getJSONArray("expect").strings(), NachosSearchRules.order(c.getString("query"), library, hits).map { it.title.key })
        }
    }

    @Test fun aShowOnTheServerIsFoundWhateverItIsCalledThere() {
        val byNumber = NachosSearchRules.Title("n", true, listOf("HaKokhav HaBa"), 49013, null, 2013)
        val hit = NachosSearchRules.Hit(49013, true, listOf("הכוכב הבא", "The Next Star"), 2013)
        assertEquals(listOf("n"), NachosSearchRules.order("הכוכב הבא", listOf(byNumber), listOf(hit)).map { it.title.key })
        // The server has neither a number nor this name for it; its own search still found it.
        val bare = byNumber.copy(tmdb = null)
        assertEquals(emptyList<String>(), NachosSearchRules.order("הכוכב הבא", listOf(bare), emptyList()).map { it.title.key })
        assertEquals(listOf("n"), NachosSearchRules.order("הכוכב הבא", listOf(bare), emptyList(), setOf("n")).map { it.title.key })
    }

    // ── Posters ──
    @Test fun postersSayTheSameEverywhere() {
        val all = cases("poster-cases.json")
        val today = LocalDate.parse(all.getString("now").take(10))
        val style = NachosPosterStyle()
        all.getJSONArray("words").objects().forEach { c ->
            val t = c.getJSONObject("title")
            val hebrew = c.getString("language") == "he"
            val ids = t.optJSONArray("genre_ids")?.let { g -> (0 until g.length()).map(g::getInt) }.orEmpty()
            val w = style.words(t.optDouble("vote_average").takeIf { !it.isNaN() }, if (t.has("vote_count")) t.getInt("vote_count") else null,
                NachosGenres.names(ids, hebrew).firstOrNull().orEmpty(), t.optString("release_date").ifEmpty { null }, c.optInt("place"), c.optBoolean("numbered"), hebrew, today)
            val e = c.getJSONObject("expect")
            fun clean(s: String) = s.replace("\u2066", "").replace("\u2069", "")
            assertEquals(c.toString(), listOf(clean(e.optString("tag")), e.optString("genre"), e.optString("rating")), listOf(clean(w.tag), w.genre, w.rating))
        }
        fun near(said: org.json.JSONArray, got: Int) = listOf(16, 8, 0).withIndex().all { (i, by) -> abs(said.getInt(i) - (got shr by and 255)) <= 3 }
        all.getJSONArray("colors").objects().forEach { c ->
            val bytes = Base64.getDecoder().decode(c.getString("rgb"))
            val pixels = IntArray(bytes.size / 3) { i -> (bytes[i * 3].toInt() and 255 shl 16) or (bytes[i * 3 + 1].toInt() and 255 shl 8) or (bytes[i * 3 + 2].toInt() and 255) }
            val (tab, fade) = style.colors(pixels, c.getInt("width"), c.getInt("height"))
            val e = c.getJSONObject("expect")
            assertTrue("tab ${e.getJSONArray("tab")} got %06x".format(tab), near(e.getJSONArray("tab"), tab))
            assertTrue("fade ${e.getJSONArray("fade")} got %06x".format(fade), near(e.getJSONArray("fade"), fade))
        }
    }

    @Test fun aPosterStyleThatMakesNoSenseIsTheBuiltInOne() {
        assertEquals(NachosPosterStyle(), NachosPosterStyle.parse(null))
        assertEquals(NachosPosterStyle(), NachosPosterStyle.parse("not json"))
        assertEquals(NachosPosterStyle.Mode.PLAIN, NachosPosterStyle.parse("""{"mode":"plain"}""").mode)
        assertEquals(40, NachosPosterStyle.parse("""{"strength":-5}""").strength)
    }

    // ── Saved titles ──
    private fun saved(id: String, at: Long) = SavedLibraryItem(id, "movie", id, null, PosterShape.POSTER, null, null, null, null, emptyList(), null, addedAt = at)
    private val name = { type: String, id: String -> if (id.startsWith("tmdb:")) "$type:$id" else null }

    @Test fun onlyWhatChangedIsSentAndAnEmptyTvRemovesNothing() {
        val known = mapOf("movie:tmdb:1" to (true to 50L), "movie:tmdb:2" to (true to 60L), "movie:tmdb:3" to (false to 900L))
        val state = LibrarySyncState(items = listOf(saved("tmdb:1", 50), saved("tmdb:3", 100), saved("tmdb:4", 70), saved("tt9", 1)))
        val changes = NachosSavedRules.changes(state, known, 1_000, name)
        assertEquals(listOf("movie:tmdb:3", "movie:tmdb:4"), changes.map { it.key })
        assertEquals("saved again after it was taken off elsewhere", 901L, changes[0].at)
        assertEquals("nothing here isn't a removal", emptyList<NachosSavedItem>(), NachosSavedRules.changes(LibrarySyncState(items = emptyList()), known, 1_000, name))
    }

    // ── History ──
    @Test fun anIphonesEntryWithoutANameIsTaken() {
        val item = NachosHistoryItem.fromJson(JSONObject("""{"key":"movie:tmdb:603","progress":{"position":600000,"duration":8160000,"at":5000}}"""))
        assertEquals("movie:tmdb:603", item!!.title)
        val effect = NachosHistoryRules.onProgress(item, null) as NachosHistoryRules.Effect.Save
        assertEquals(5000L, effect.at)
    }

    // ── My Nachos ──
    private fun progress(id: String, at: Long, type: String = "movie", part: Long = 10, season: Int? = null, episode: Int? = null, poster: String? = null) = WatchProgress(
        contentId = id, contentType = type, name = id, poster = poster, backdrop = null, logo = null, videoId = id, season = season, episode = episode, episodeTitle = null,
        position = part, duration = 100, lastWatched = at)

    @Test fun oneCardForATitleUnderTwoIds() {
        NachosIds.learn("movie", "tt0133093", 603)
        val going = NachosMyRules.continueWatching(listOf(progress("tt0133093", 5), progress("tmdb:603", 9), progress("tmdb:7", 7), progress("tmdb:8", 8, part = 99)))
        assertEquals(listOf("tmdb:603", "tmdb:7"), going.map { it.contentId })
        val history = NachosMyRules.history(
            listOf(WatchedItem("s1", "series", "Show", 1, 1, 10), WatchedItem("s1", "series", "Show", 1, 2, 20)),
            listOf(progress("tmdb:603", 15), progress("tt0133093", 3, poster = "https://p/x.jpg")))
        assertEquals(listOf("s1", "tt0133093"), history.map { it.id })
        assertEquals("the entry with the picture is shown", "https://p/x.jpg", history[1].poster)
    }

    @Test fun likedIsWhatThePersonSaidAndTasteNeedsEnough() {
        val marks = listOf(NachosMark("movie:tmdb:1", 2, 10, false), NachosMark("movie:tmdb:2", 1, 20, true), NachosMark("movie:tmdb:3", -1, 30, false), NachosMark("series:tmdb:4", 1, 40, false))
        assertEquals(listOf("series:tmdb:4", "movie:tmdb:1"), NachosMyRules.liked(marks))
        val seen = (11..16).map { NachosMyRules.preview("tmdb:$it", "movie", "t$it", null) }
        assertTrue("4 marked and 6 watched", NachosMyRules.knowsTaste(seen, marks))
        assertFalse("the same title twice counts once", NachosMyRules.knowsTaste(seen.drop(1) + NachosMyRules.preview("tmdb:1", "movie", "", null), marks))
        val cards = mapOf("movie:tmdb:1" to seen[0].copy(genres = listOf("Drama")), "movie:tmdb:3" to seen[0].copy(genres = listOf("Horror")),
            "movie:tmdb:11" to seen[0].copy(genres = listOf("Horror", "Comedy")))
        val genres = NachosMyRules.genres(seen, marks, cards)
        assertEquals("not for me takes away", listOf("Drama", "Comedy"), genres.map { it.first })
        assertEquals(1f, genres[0].second)
    }

    // ── What is kept between runs ──
    @Test fun rowsAndLibrariesAreReadBackAsTheyWere() {
        val row = NachosMyRules.preview("tmdb:1", "series", "שם", "https://p/1.jpg").copy(genres = listOf("דרמה"), imdbRating = 7.5f, voteCount = 12)
        NachosRowStore(folder.root).write("k", NachosRowContent(listOf(row), true, 5, "n"))
        val back = NachosRowStore(folder.root).read("k")!!
        assertEquals(listOf(row), back.items); assertTrue(back.hasMore); assertEquals("n", back.name)
        assertNull(NachosRowStore(folder.root).read("other"))

        val entries = listOf(ServerIndexEntry("1", TrackingExternalIds(tmdb = 49013, imdb = "tt1234567"), 2013, listOf("הכוכב הבא", "The Next Star"), ServerMediaKind.SERIES), ServerIndexEntry("2", TrackingExternalIds()))
        val lib = folder.newFolder()
        NachosLibraryIndexStore(lib).write("server", entries, 77)
        val (read, at) = NachosLibraryIndexStore(lib).read("server")!!
        assertEquals(entries.map { listOf(it.itemId, it.ids.tmdb, it.ids.imdb, it.year, it.kind, it.names) }, read.map { listOf(it.itemId, it.ids.tmdb, it.ids.imdb, it.year, it.kind, it.names) })
        assertEquals(77L, at)
        assertNull(NachosLibraryIndexStore(lib).read("another"))
    }

    @Test fun aTitlesCardKeepsTheIdItIsOpenedBy() {
        val mine = NachosMyRules.preview("tt1", "movie", "Old name", null)
        val full = NachosMyRules.complete(mine, NachosMyRules.preview("tmdb:9", "movie", "שם", "https://p/9.jpg").copy(genres = listOf("דרמה")))
        assertEquals("tt1", full.id); assertEquals("שם", full.name); assertEquals("https://p/9.jpg", full.poster); assertEquals(ContentType.MOVIE, full.type)
    }
}
