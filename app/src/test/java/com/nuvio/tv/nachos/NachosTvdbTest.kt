package com.nuvio.tv.nachos

import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.domain.model.Video
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NachosTvdbTest {
    private fun video(episode: Int, title: String, overview: String?, thumbnail: String? = null) =
        Video(id = "v$episode", title = title, released = null, thumbnail = thumbnail, season = 1, episode = episode, overview = overview)

    private val meta = Meta(
        id = "tmdb:99407", type = ContentType.SERIES, name = "The Next Star", poster = "p", posterShape = com.nuvio.tv.domain.model.PosterShape.POSTER,
        background = null, logo = null, description = "A singing contest", releaseInfo = null, imdbRating = null, genres = emptyList(),
        runtime = null, director = emptyList(), cast = emptyList(),
        videos = listOf(video(1, "Episode 1", null), video(2, "שם קיים", "תיאור קיים", "own.jpg"), video(3, "Episode 3", null)),
        country = null, awards = null, language = "he", links = emptyList()
    )

    private val answer = """{"title":"series:tmdb:99407","name":"הכוכב הבא","overview":"תחרות שירה","episodes":[
        {"season":1,"episode":1,"name":"אודישנים","overview":"פתיחה","still":"https://artworks.thetvdb.com/a.jpg"},
        {"season":1,"episode":2,"name":"אחר","overview":"אחר","still":"http://plain/b.jpg"}]}"""

    @Test fun fillsOnlyWhatIsNotHebrewAlready() {
        val filled = NachosTvdb.merge(meta, NachosTvdb.parse(answer)!!, true)
        assertEquals("הכוכב הבא", filled.name)
        assertEquals("תחרות שירה", filled.description)
        assertEquals("p", filled.poster)
        assertEquals(listOf("אודישנים", "שם קיים", "Episode 3"), filled.videos.map { it.title })
        assertEquals(listOf("פתיחה", "תיאור קיים", null), filled.videos.map { it.overview })
        assertEquals(listOf("https://artworks.thetvdb.com/a.jpg", "own.jpg", null), filled.videos.map { it.thumbnail })
    }

    @Test fun englishPageKeepsEnglishTexts() {
        val filled = NachosTvdb.merge(meta, NachosTvdb.parse(answer)!!, false)
        assertEquals("The Next Star", filled.name)
        assertEquals("A singing contest", filled.description)
    }

    @Test fun brokenAnswersChangeNothing() {
        assertNull(NachosTvdb.parse("""{"error":"unknown_action"}"""))
        assertNull(NachosTvdb.parse("not json"))
        assertEquals(emptyList<NachosSearchRules.Hit>(), NachosTvdb.hits("""{"error":"x"}"""))
    }

    @Test fun searchAnswersJoinTmdb() {
        val tmdb = listOf(NachosSearchRules.Hit(99407, true, listOf("The Next Star"), 2013, null), NachosSearchRules.Hit(7969, true, listOf("The Next Star"), 2008, null))
        val extra = NachosTvdb.hits("""{"hits":[{"type":"series","tmdb":99407,"names":["הכוכב הבא","The Next Star"],"year":2013,"imdb":"tt3188724"},{"type":"series","tmdb":555,"names":["אחרת"],"year":null,"imdb":null}]}""")
        val joined = NachosTvdb.join(tmdb, extra)
        assertEquals(listOf(99407L, 7969L, 555L), joined.map { it.tmdb })
        assertEquals(listOf("The Next Star", "הכוכב הבא"), joined[0].names)
        assertEquals("tt3188724", joined[0].imdb)
        assertNull(joined[2].year)
        assertNull(joined[2].imdb)
    }
}
