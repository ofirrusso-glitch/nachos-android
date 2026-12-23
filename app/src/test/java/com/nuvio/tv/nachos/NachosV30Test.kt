package com.nuvio.tv.nachos

import com.nuvio.tv.core.tracking.TrackingExternalIds
import com.nuvio.tv.data.mediaserver.ServerMediaKind
import com.nuvio.tv.domain.model.AddonCatalogCollectionSource
import com.nuvio.tv.domain.model.CollectionFolder
import com.nuvio.tv.domain.model.FolderViewMode
import com.nuvio.tv.domain.model.MetaTrailer
import com.nuvio.tv.domain.model.TmdbCollectionMediaType
import com.nuvio.tv.domain.model.TmdbCollectionSource
import com.nuvio.tv.domain.model.TmdbCollectionSourceType
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NachosV30Test {
    @get:Rule val folder = TemporaryFolder()

    @Before @After fun forget() = NachosWrongIds.clearForTests()

    private fun JSONArray.objects() = (0 until length()).map(::getJSONObject)
    private fun JSONArray.strings() = (0 until length()).map(::getString)

    // ── 5.2: a title the media server gave another title's number ──
    @Test fun aTitleWithAnotherTitlesNumberIsFound() {
        val all = JSONObject(javaClass.getResource("/nachos/search-cases.json")!!.readText()).getJSONArray("wrongNumbers").objects()
        assertTrue(all.size >= 6)
        all.forEach { c ->
            val library = c.getJSONArray("library").objects().map { t ->
                NachosSearchRules.Title(t.getString("key"), t.getString("kind") == "series", t.getJSONArray("names").strings(), t.optLong("tmdb").takeIf { it > 0 }, null, t.optInt("year").takeIf { it > 0 })
            }
            val hits = c.getJSONArray("tmdb").objects().map { h -> NachosSearchRules.Hit(h.getLong("id"), h.getString("kind") == "series", h.getJSONArray("names").strings(), h.optInt("year").takeIf { it > 0 }) }
            val what = c.getString("what")
            assertEquals(what, c.getJSONArray("expect").strings(), NachosSearchRules.order(c.getString("query"), library, hits).map { it.title.key })
            val right = c.getJSONObject("right")
            assertEquals(what, right.keys().asSequence().associateWith { right.getLong(it) }, NachosSearchRules.mislabelled(library, hits).associate { (t, h) -> t.key to h.tmdb })
        }
    }

    @Test fun theRightNumberIsKeptForTheNextTime() {
        val file = File(folder.root, "ids.json")
        val wrong = TrackingExternalIds(tmdb = 7969, imdb = "tt1314267")
        NachosWrongIds.load(file)
        NachosWrongIds.learn(ServerMediaKind.SERIES, wrong, 2013, 99407)
        NachosWrongIds.clearForTests()
        assertEquals(wrong, NachosWrongIds.corrected(ServerMediaKind.SERIES, wrong, 2013))
        NachosWrongIds.load(file)
        assertEquals(TrackingExternalIds(tmdb = 99407), NachosWrongIds.corrected(ServerMediaKind.SERIES, wrong, 2013))
        // The show that number does belong to, and a movie with the same number, are left alone.
        assertEquals(wrong, NachosWrongIds.corrected(ServerMediaKind.SERIES, wrong, 2008))
        assertEquals(wrong, NachosWrongIds.corrected(ServerMediaKind.MOVIE, wrong, 2013))
        assertTrue(NachosWrongIds.isWrong(2008, 2013))
        assertFalse(NachosWrongIds.isWrong(2012, 2013))
        assertFalse(NachosWrongIds.isWrong(null, 2013))
    }

    // ── 4.2, 4.5: collections ──
    @Test fun aCollectionIsAGridOnlyWhenItWasAskedFor() {
        assertEquals(FolderViewMode.TABBED_GRID, FolderViewMode.fromString("TABBED_GRID"))
        assertEquals(FolderViewMode.ROWS, FolderViewMode.fromString("rows"))
        for (v in listOf(null, "", "follow_layout", "something new")) assertEquals(FolderViewMode.FOLLOW_LAYOUT, FolderViewMode.fromString(v))
    }

    @Test fun moviesAndShowsAreToldApartByWhatTheyHold() {
        fun list(kind: TmdbCollectionMediaType) = TmdbCollectionSource(TmdbCollectionSourceType.DISCOVER, "Best Movies", mediaType = kind)
        assertEquals("series", nachosKindOf(list(TmdbCollectionMediaType.TV)))
        assertEquals("movie", nachosKindOf(list(TmdbCollectionMediaType.MOVIE)))
        assertEquals("series", nachosKindOf(AddonCatalogCollectionSource("a", "series", "top-movies")))
        assertNull(nachosKindOf(AddonCatalogCollectionSource("a", "channel", "x")))
        val shows = CollectionFolder("1", "Drama", sources = listOf(list(TmdbCollectionMediaType.TV)))
        assertEquals("series", nachosKindOf(shows))
        assertNull(nachosKindOf(shows.copy(sources = shows.sources + list(TmdbCollectionMediaType.MOVIE))))
        // What the cards inside a card open counts too.
        assertNull(nachosKindOf(shows.copy(folders = listOf(CollectionFolder("2", "Drama", sources = listOf(list(TmdbCollectionMediaType.MOVIE)))))))
        assertNull(nachosKindOf(CollectionFolder("3", "Empty")))
    }

    // ── 2.1: the row under a title's information ──
    @Test fun videosComeInTheirOrderAndOnce() {
        fun v(type: String?, key: String?, url: String? = null) = MetaTrailer(type = type, name = key, ytId = key, url = url)
        val row = NachosVideoRules.row(
            listOf(v("BehindTheScenes", null, "http://s/2"), v("Trailer", null, "http://s/1")),
            listOf(v("Clip", "c"), v("Behind the Scenes", "b"), v("Trailer", "t1"), v("Teaser", "x"), v("Trailer", "t2"), v("Trailer", "t1"), v("Trailer", null))
        )
        assertEquals(listOf("http://s/1", "http://s/2", "t1", "t2", "x", "c", "b"), row.map { it.playbackKey })
        assertEquals(NachosVideoRules.label("BehindTheScenes"), NachosVideoRules.label("Behind the Scenes"))
        assertNull(NachosVideoRules.label(null))
        assertEquals(20, NachosVideoRules.row(emptyList(), List(50) { v("Trailer", "k$it") }).size)
        assertTrue(NachosVideoRules.row(emptyList(), emptyList()).isEmpty())
    }

    // ── 6.1: My Nachos ──
    @Test fun whatTheServerSaysAboutAPersonIsReadAsItIs() {
        val a = NachosMyAnswer.parse(
            """{"statuses":{"watching":[{"title":"series:tmdb:1396","season":2,"episode":5,"progress":0.4,"watched":12,"episodes":62},{"season":1}],"completed":[{"title":"movie:tmdb:1","progress":null}]},
            "stats":{"movies":41,"shows":9,"episodes":212,"hours":251,"days30":12},
            "taste":{"titles":38,"genres":[{"id":18,"share":0.31}],"people":[{"name":"A","job":"director","titles":4},{"name":""}],"rating":null},"complete":false}"""
        )!!
        assertEquals(listOf(NachosStanding("series:tmdb:1396", 12, 62, 0.4f, 2, 5)), a.statuses[NachosStatus.WATCHING])
        assertNull(a.statuses.getValue(NachosStatus.COMPLETED).single().progress)
        assertEquals(emptyList<NachosStanding>(), a.statuses[NachosStatus.PLANNED])
        assertEquals(NachosStats(41, 9, 212, 251, 12), a.stats)
        val taste = a.taste!!
        assertEquals(listOf(NachosTasteProfile.Person("A", true, 4)), taste.people)
        // Parts there wasn't enough behind stay unsaid.
        assertNull(taste.movies); assertNull(taste.rating); assertTrue(taste.decades.isEmpty())
        assertFalse(a.complete)
        assertNull(NachosMyAnswer.parse("""{"statuses":{},"stats":{},"taste":null}""")!!.taste)
        assertNull(NachosMyAnswer.parse("""{"error":"x"}"""))
    }

    // ── 8.2: settings that follow the person ──
    private val defaults = NachosSettingsRules.DEFAULTS

    @Test fun aNewDeviceSaysNothing() = assertTrue(NachosSettingsRules.changes(defaults, emptyMap(), 100).isEmpty())

    @Test fun onlyWhatWasChangedHereIsSent() {
        val now = defaults + ("play.seekStep" to "30") + ("subtitles.size" to "150")
        val first = NachosSettingsRules.changes(now, emptyMap(), 100)
        assertEquals(setOf("play.seekStep", "subtitles.size"), first.keys)
        assertTrue(first.values.all { !it.sent && it.at == 100L })
        val sent = first.mapValues { it.value.copy(sent = true) }
        assertTrue(NachosSettingsRules.changes(now, sent, 200).isEmpty())
        // Back to what the app comes with is a choice too.
        val back = NachosSettingsRules.changes(defaults, sent, 300)
        assertEquals("10", back.getValue("play.seekStep").value)
        assertEquals(300L, back.getValue("play.seekStep").at)
    }

    @Test fun aValueThisTvSaysDifferentlyIsNotAChange() {
        // Another device chose 33% behind the subtitles; a screen that keeps it as 33.3% didn't change it.
        val known = mapOf("subtitles.background" to NachosKnownSetting("33", 500, "34", true))
        assertTrue(NachosSettingsRules.changes(mapOf("subtitles.background" to "34"), known, 600).isEmpty())
        // Not written yet (it waits for the film to end): nothing to compare with.
        assertTrue(NachosSettingsRules.changes(mapOf("app.language" to "\"he\""), mapOf("app.language" to NachosKnownSetting("\"en\"", 500, null, true)), 600).isEmpty())
    }

    @Test fun theLaterChoiceWinsAlsoWithAClockThatIsBehind() {
        val known = mapOf("look.black" to NachosKnownSetting("true", 5_000, "true", true))
        val change = NachosSettingsRules.changes(mapOf("look.black" to "false"), known, 1_000).getValue("look.black")
        assertEquals(5_001L, change.at)
        assertTrue(NachosSettingsRules.wins(5_002, change))
        assertFalse(NachosSettingsRules.wins(5_001, change))
        assertTrue(NachosSettingsRules.wins(1, null))
    }

    @Test fun valuesTravelAsTheContractSays() {
        assertEquals("1.25", NachosSettingsRules.text(1.25f))
        assertEquals("1", NachosSettingsRules.text(1f))
        assertEquals("true", NachosSettingsRules.text(true))
        assertEquals("\"he\"", NachosSettingsRules.text("he"))
        for ((_, v) in defaults) assertEquals(v, NachosSettingsRules.text(NachosSettingsRules.value(v)!!))
        assertEquals("#ffff00", NachosSettingsRules.color(0xFFFFFF00.toInt()))
        assertEquals(0xFFFFFF00.toInt(), NachosSettingsRules.color("#FFFF00"))
        assertNull(NachosSettingsRules.color("yellow"))
        for (p in 0..100) assertEquals(p, NachosSettingsRules.coverOf(NachosSettingsRules.cover(p)))
        for (s in listOf("small", "medium", "large")) assertEquals(s, NachosSettingsRules.size(NachosSettingsRules.width(s)!!))
    }

    // ── 4.1: a list's title that isn't on the server ──
    @Test fun aTitleThatIsNotHereSaysSo() {
        val away = NachosPosterLook.awayOnly(NachosPosterStyle(), true)
        assertEquals("לא בשרת", away.words.tag)
        assertTrue(away.away)
        assertNotEquals(away.key, away.copy(away = false).key)
    }
}
