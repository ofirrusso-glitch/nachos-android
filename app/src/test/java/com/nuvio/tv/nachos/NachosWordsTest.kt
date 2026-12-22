package com.nuvio.tv.nachos

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class NachosWordsTest {
    private val published = """[{"id":"c1","title":"Streaming","titles":{"he":"שירותי סטרימינג","en":"Streaming"},"viewMode":"ROWS","folders":[
        {"id":"f1","title":"Netflix","titles":{"he":"  ","en":""},"description":"Everything on Netflix","descriptions":{"he":"כל מה שבנטפליקס"},
         "sources":[{"provider":"nachos","mediaType":"MOVIE","title":"Movies","titles":{"he":"סרטים"},"items":[{"id":603}]}]},
        {"id":"f2","title":"Plain","sources":[]}]}]"""

    @Test
    fun namesFollowTheAppsLanguage() {
        val he = JSONArray(NachosWords.collectionsIn(published, "he")).getJSONObject(0)
        assertEquals("שירותי סטרימינג", he.getString("title"))
        val card = he.getJSONArray("folders").getJSONObject(0)
        assertEquals("an empty name in a language is no name", "Netflix", card.getString("title"))
        assertEquals("כל מה שבנטפליקס", card.getString("description"))
        assertEquals("סרטים", card.getJSONArray("sources").getJSONObject(0).getString("title"))
        assertEquals(603, card.getJSONArray("sources").getJSONObject(0).getJSONArray("items").getJSONObject(0).getInt("id"))
        val en = JSONArray(NachosWords.collectionsIn(published, "en")).getJSONObject(0)
        assertEquals("Streaming", en.getString("title"))
        assertEquals("Everything on Netflix", en.getJSONArray("folders").getJSONObject(0).getString("description"))
        assertEquals("Movies", en.getJSONArray("folders").getJSONObject(0).getJSONArray("sources").getJSONObject(0).getString("title"))
        assertEquals("ROWS", en.getString("viewMode"))
    }

    @Test
    fun homeRowsHaveBothNames() {
        val layout = NachosHomeLayout.parse("""{"rows":[
            {"key":"a","type":"tmdb","path":"movie/popular","title":"Popular","titles":{"he":"פופולרי"}},
            {"key":"b","type":"builtin","id":"for_you","title":null},
            {"key":"c","type":"collection","id":"c1","title":"Mine","titles":{"he":"שלי"}}]}""")!!
        assertEquals("פופולרי", layout.rows[0].titleIn("he"))
        assertEquals("Popular", layout.rows[0].titleIn("en"))
        assertNull("a built-in row without a name keeps the app's own", layout.rows[1].titleIn("he"))
        assertEquals("שלי", layout.collections!![0].titleIn("he"))
        assertEquals("Mine", layout.collections!![0].titleIn("en"))
    }

    @Test
    fun hebrewPosterOfABetterPostersPicture() {
        assertEquals("tt0133093", NachosHebrewPosters.titleOf("https://btttr.cc/poster/imdb/poster-default/tt0133093.jpg?fallback=true")?.imdb)
        assertEquals(NachosHebrewPosters.Title(null, "tv", 1396), NachosHebrewPosters.titleOf("https://btttr.cc/poster/tmdb/poster-default/series-1396.jpg?fallback=true"))
        assertNull(NachosHebrewPosters.titleOf("https://image.tmdb.org/t/p/w500/abc.jpg"))
        assertNull(NachosHebrewPosters.titleOf("https://example.com/btttr.cc/x.jpg"))
        val images = JSONObject("""{"posters":[
            {"iso_639_1":"en","file_path":"/en.jpg","width":2000,"aspect_ratio":0.667,"vote_average":9},
            {"iso_639_1":"he","file_path":"/tiny.jpg","width":120,"aspect_ratio":0.667,"vote_average":9},
            {"iso_639_1":"he","file_path":"/wide.jpg","width":2000,"aspect_ratio":1.778,"vote_average":9},
            {"iso_639_1":"he","file_path":"/small.jpg","width":500,"aspect_ratio":0.667,"vote_average":5.1},
            {"iso_639_1":"he","file_path":"/best.jpg","width":1000,"aspect_ratio":0.667,"vote_average":5.1}]}""")
        assertEquals("/best.jpg", NachosHebrewPosters.hebrewPoster(images))
        assertNull(NachosHebrewPosters.hebrewPoster(JSONObject("""{"posters":[{"iso_639_1":null,"file_path":"/x.jpg","width":1000,"aspect_ratio":0.667}]}""")))
        assertNull(NachosHebrewPosters.hebrewPoster(JSONObject()))
    }
}
