package com.nuvio.tv.nachos

import com.nuvio.tv.domain.model.WatchProgress
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What is shared between devices: titles by any of their ids, history, marks, posters, the sign-in code. */
class NachosSharedTest {
    @After fun forget() = NachosIds.clearForTests()

    // ── Hebrew tracks inside a video ──
    private val same: (String, String) -> Boolean = { a, b -> a.lowercase().take(2) == b || (b == "he" && a.lowercase() in setOf("heb", "iw")) }

    @Test fun aHebrewTrackIsKnownByItsLanguageOrItsName() {
        for ((language, name) in listOf("he" to null, "heb" to "SDH", null to "Hebrew", "" to "Heb SRT", "und" to "עברית", "mis" to "hebrew.forced"))
            assertTrue("$language/$name", NachosSubtitleRules.isHebrewTrack(language, name, same))
        for ((language, name) in listOf("en" to "Hebrew dub notes", null to null, null to "The Hebrews", "und" to "English", "ar" to "עברית"))
            assertFalse("$language/$name", NachosSubtitleRules.isHebrewTrack(language, name, same))
    }

    @Test fun signsAndForcedTracksAreNotAWholeSubtitle() {
        for (n in listOf("Hebrew (Forced)", "Signs & Songs", "עברית כפוי")) assertTrue(n, NachosSubtitleRules.isPartial(n))
        for (n in listOf("Hebrew", "Hebrew SDH", null, "Design")) assertFalse("$n", NachosSubtitleRules.isPartial(n))
    }

    // ── Ids ──
    @Test fun titleIdsInEveryFormTheAppUses() {
        assertEquals(NachosTitleId("tt0903747", null, 2, 5), NachosTitleId.of("tt0903747:2:5"))
        assertEquals(NachosTitleId(null, 1396, 2, 5), NachosTitleId.of("tmdb:1396", "tmdb:1396:2:5"))
        assertEquals(NachosTitleId(null, 603), NachosTitleId.of("movie:tmdb:603"))
        assertEquals("both names of one show complete each other", NachosTitleId("tt0903747", 1396, 1, 1), NachosTitleId.of("tmdb:1396", "tt0903747:1:1"))
        assertEquals("what is playing wins over the id", 7, NachosTitleId.of("tt0903747", "tt0903747:2:5", 3, 7)?.episode)
        assertNull(NachosTitleId.of("server|abc", null))
        assertNull(NachosTitleId.of(null))
    }

    @Test fun oneFilmUnderThreeIdsIsOneTitle() {
        assertFalse(NachosIds.same("tmdb:603", "tt0133093", "movie"))
        NachosIds.learn("movie", "tt0133093", 603)
        NachosIds.learn("movie", "server|1|a", 603)
        assertTrue(NachosIds.same("tmdb:603", "tt0133093", "movie"))
        assertTrue(NachosIds.same("tt0133093", "server|1|a", "movie"))
        assertFalse("a film and a show can have one number", NachosIds.same("tmdb:603", "tt0133093", "series"))
        assertEquals(setOf("tmdb:603", "tt0133093", "server|1|a"), NachosIds.allNames("movie", "tmdb:603"))
        assertEquals(setOf("tt9"), NachosIds.allNames("movie", "tt9"))
    }

    // ── History ──
    private fun progress(position: Long, duration: Long, at: Long, season: Int? = null, episode: Int? = null) = WatchProgress(
        contentId = "tmdb:603", contentType = if (season == null) "movie" else "series", name = "Title", poster = "https://192.168.1.5/Items/1?api_key=x", backdrop = null, logo = null,
        videoId = "v", season = season, episode = episode, episodeTitle = null, position = position, duration = duration, lastWatched = at)

    @Test fun whatIsToldAboutAnEpisode() {
        assertEquals("series:tmdb:1396:2:5", NachosHistoryRules.key("series:tmdb:1396", 2, 5))
        assertNull(NachosHistoryRules.key("series:tmdb:1396", null, 5))
        assertNull(NachosHistoryRules.key("server|1", null, null))
        val half = NachosHistoryRules.ofProgress("movie:tmdb:603", progress(3_000_000, 7_200_000, 50))!!
        assertEquals(50L, half.progressAt); assertFalse(half.watched)
        assertFalse("the media server's address and key go nowhere", half.toJson().toString().contains("192.168"))
        val done = NachosHistoryRules.ofProgress("movie:tmdb:603", progress(7_100_000, 7_200_000, 60))!!
        assertTrue(done.watched); assertEquals(60L, done.watchedAt)
        val back = NachosHistoryItem.fromJson(JSONObject(done.toJson().toString()))!!
        assertEquals(done.position, back.position); assertEquals(done.watchedAt, back.watchedAt)
        assertNull(NachosHistoryItem.fromJson(JSONObject("""{"key":"nonsense"}""")))
    }

    @Test fun theLaterDeviceWins() {
        fun other(position: Long, at: Long) = NachosHistoryItem("movie:tmdb:603", position, 7_200_000, at)
        val here = progress(1_000_000, 7_200_000, 100)
        assertEquals(NachosHistoryRules.Effect.Save(2_000_000, 7_200_000, 200), NachosHistoryRules.onProgress(other(2_000_000, 200), here))
        assertEquals(NachosHistoryRules.Effect.Nothing, NachosHistoryRules.onProgress(other(2_000_000, 90), here))
        assertEquals("the same change coming back changes nothing", NachosHistoryRules.Effect.Nothing, NachosHistoryRules.onProgress(other(1_000_000, 100), here))
        assertEquals(NachosHistoryRules.Effect.Remove, NachosHistoryRules.onProgress(NachosHistoryItem("movie:tmdb:603", progressAt = 300), here))
        assertEquals("already gone here", NachosHistoryRules.Effect.Nothing, NachosHistoryRules.onProgress(NachosHistoryItem("movie:tmdb:603", progressAt = 300), null))
        val watched = NachosHistoryItem("movie:tmdb:603", watched = true, watchedAt = 400)
        assertEquals("watched elsewhere: no longer half way here", NachosHistoryRules.Effect.Save(7_200_000, 7_200_000, 400), NachosHistoryRules.onProgress(watched, here))
    }

    @Test fun onlyNewsIsSent() {
        val item = NachosHistoryItem("movie:tmdb:603", 1, 2, progressAt = 10, watched = true, watchedAt = 20)
        assertNull(NachosHistoryRules.news(item, 10L to 20L))
        val part = NachosHistoryRules.news(item, 10L to 5L)!!
        assertNull(part.progressAt); assertEquals(20L, part.watchedAt)
        assertEquals(item, NachosHistoryRules.news(item, null))
        val joined = NachosHistoryRules.join(NachosHistoryItem("k", 5, 9, 100, name = "A"), NachosHistoryItem("k", 1, 9, 50, watched = true, watchedAt = 70))
        assertEquals(5L, joined.position); assertTrue(joined.watched)
    }

    // ── Likes ──
    @Test fun aLikeTakenOffStaysOff() {
        val data = JSONObject().put("movie:tmdb:1", NachosTasteRules.mark(2, 100, false))
        val sent = NachosTasteRules.unsent(data, first = false)
        assertEquals(1, sent.length())
        NachosTasteRules.join(data, sent, JSONArray())
        assertEquals("sent once", 0, NachosTasteRules.unsent(data, first = false).length())
        // Taken off on the phone.
        NachosTasteRules.join(data, JSONArray(), JSONArray("""[{"item":"movie:tmdb:1","signal":0,"at":200}]"""))
        assertEquals(0, data.getJSONObject("movie:tmdb:1").getInt("s"))
        assertEquals("and not put back by this TV", 0, NachosTasteRules.unsent(data, first = false).length())
    }

    @Test fun aMarkMadeMeanwhileIsKeptForTheNextRound() {
        val data = JSONObject().put("movie:tmdb:1", NachosTasteRules.mark(-1, 300, false))
        NachosTasteRules.join(data, JSONArray(), JSONArray("""[{"item":"movie:tmdb:1","signal":2,"at":200}]"""))
        assertEquals(-1, data.getJSONObject("movie:tmdb:1").getInt("s"))
        assertEquals(1, NachosTasteRules.unsent(data, first = false).length())
    }

    @Test fun marksOfAnOlderVersionNeverWinOverNewerOnes() {
        val old = JSONObject().put("movie:tmdb:1", JSONObject().put("s", 2).put("t", 5))
        assertEquals(0, NachosTasteRules.unsent(old, first = false).length())
        assertTrue(NachosTasteRules.unsent(old, first = true).getJSONObject(0).getBoolean("auto"))
    }

    // ── The code on the TV ──
    @Test fun whatTheTvDoesWhenAskingFails() {
        fun failed(reason: NachosAccountException.Reason, code: String? = null) = NachosLinkRules.after(NachosAccountException(reason, null, code))
        assertEquals(NachosLinkRules.Next.KEEP, NachosLinkRules.after(java.io.IOException("no network")))
        for (c in listOf("code_expired", "bad_code", "code_used")) assertEquals(c, NachosLinkRules.Next.NEW_CODE, failed(NachosAccountException.Reason.AUTH, c))
        assertEquals(NachosLinkRules.Next.NEW_CODE_AND_SAY, failed(NachosAccountException.Reason.DEVICE_LIMIT, "device_limit"))
    }

    // ── Search ──
    private fun found(typed: String, vararg names: String) =
        NachosSearchRules.order(typed, listOf(NachosSearchRules.Title("a", true, names.toList(), null, null, null)), emptyList()).isNotEmpty()

    @Test fun titlesAreFoundInHebrewAndEnglish() {
        val next = arrayOf("The Next Star", "הכוכב הבא לאירוויזיון")
        for (typed in listOf("הכוכב הבא", "כוכב הבא", "הכוכב", "next star", "The Next", "NEXT")) assertTrue(typed, found(typed, *next))
        assertTrue("quote marks and points don't matter", found("צהל", "צה\"ל"))
        assertTrue(found("שלום", "שָׁלוֹם"))
        assertTrue(found("בית-ספר", "בית ספר לאהבה"))
        assertTrue(found("ארץ נהדרת", "ארץ נהדרת"))
        assertTrue(found("אירוויזיון", "אירוויזיון 2024"))
        assertTrue(found("amelie", "Amélie"))
        assertTrue(found("fast and furious", "Fast & Furious"))
    }

    @Test fun aSearchIsNotFloodedWithOtherTitles() {
        val others = listOf("Star Wars", "The Next Karate Kid", "כוכב נולד", "הבא בתור")
        for (name in others) { assertFalse(name, found("הכוכב הבא", name)); assertFalse(name, found("the next star", name)) }
        assertFalse("one short word has to be the whole name", found("it", "Italy"))
        assertTrue(found("it", "It"))
        assertFalse(found("", "Anything"))
        assertFalse("the middle of a word isn't a match", found("tar", "Star"))
    }

    // ── Posters ──
    @Test fun posterAddressesNameTheirTitle() {
        fun of(tail: String) = NachosHebrewPosters.titleOf("https://btttr.cc/key/poster/$tail")
        assertEquals("tt0133093", of("tt0133093.jpg")?.imdb)
        assertEquals(NachosHebrewPosters.Title(null, "movie", 603), of("movie-603.webp?lang=en"))
        assertEquals(NachosHebrewPosters.Title(null, "tv", 1396), of("series-1396.jpg"))
        assertNull(NachosHebrewPosters.titleOf("https://image.tmdb.org/t/p/w500/a.jpg"))
    }

    // ── Artwork colours ──
    @Test fun theLiveliestColourOfAPicture() {
        fun argb(r: Int, g: Int, b: Int) = (255 shl 24) or (r shl 16) or (g shl 8) or b
        val (deep, accent) = NachosArtColors.pick(List(900) { argb(90, 92, 95) } + List(100) { argb(230, 40, 30) })!!
        fun red(c: Int) = (c shr 16 and 255) > 2 * (c shr 8 and 255)
        assertTrue("a small bright shape wins over a grey wall", red(deep) && red(accent))
        assertTrue("white text can stand on it", (deep shr 16 and 255) < 64)
        assertNull("a grey picture has none", NachosArtColors.pick(List(1000) { argb(120, 121, 122) }))
        assertNull(NachosArtColors.pick(emptyList()))
    }

    // ── Cards inside cards, in both languages ──
    @Test fun innerCardsAreNamedInTheAppsLanguage() {
        val json = """[{"id":"c","title":"A","folders":[{"id":"1","title":"One","folders":[{"id":"2","title":"Horror","titles":{"en":"Horror","he":"אימה"},"sources":[{"provider":"tmdb","title":"New","titles":{"he":"חדש"}}]}]}]}]"""
        val inner = JSONArray(NachosWords.collectionsIn(json, "he")).getJSONObject(0).getJSONArray("folders").getJSONObject(0).getJSONArray("folders").getJSONObject(0)
        assertEquals("אימה", inner.getString("title"))
        assertEquals("חדש", inner.getJSONArray("sources").getJSONObject(0).getString("title"))
    }

    @Test fun aHomeRowCanBeATopTen() {
        val rows = NachosHomeLayout.parse("""{"rows":[{"key":"a","type":"tmdb","path":"movie/popular","ranked":true},{"key":"b","type":"tmdb","path":"tv/popular","title":"Top 10"}]}""")!!.rows
        assertTrue(rows[0].ranked); assertFalse(rows[1].ranked)
        assertNotNull(rows[1].title)
    }

    // ── Translation progress ──
    @Test fun aPercentageOnlyWhenThereIsOne() {
        assertNull(com.nuvio.tv.ui.screens.player.NachosTranslationNote.Working(0, 12).percent)
        assertNull(com.nuvio.tv.ui.screens.player.NachosTranslationNote.Working(0, 0).percent)
        assertEquals(25, com.nuvio.tv.ui.screens.player.NachosTranslationNote.Working(3, 12).percent)
        assertEquals("not done until the server says so", 99, com.nuvio.tv.ui.screens.player.NachosTranslationNote.Working(12, 12).percent)
    }
}
