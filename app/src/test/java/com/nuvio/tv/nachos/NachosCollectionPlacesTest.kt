package com.nuvio.tv.nachos

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Where collections stand on Home when the owner placed them in the dashboard. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34], application = android.app.Application::class)
class NachosCollectionPlacesTest {
    private data class R(val id: String, val collection: Boolean = false, val content: Boolean = true)

    private val json = """{"version":"v1","rows":[
        {"key":"b1","type":"builtin","id":"for_you"},
        {"key":"c1","type":"collection","id":"mine","title":"Family night"},
        {"key":"b2","type":"builtin","id":"top_movies"},
        {"key":"b3","type":"builtin","id":"top_series","hidden":true},
        {"key":"c2","type":"collection","id":"builtin:genres"},
        {"key":"c3","type":"collection","id":"builtin:awards","hidden":true}]}"""

    private fun arrange(layout: NachosHomeLayout, rows: List<R>): List<String> {
        val placed = layout.collections?.associateBy { it.id }
        val positions = layout.rows.associate { it.id to it.position }
        return NachosHomeArrange.arrange(
            rows,
            kind = { if (it.collection) NachosHomeArrange.Kind.Collection else if (it.content) NachosHomeArrange.Kind.Content(listOf(it.id), false) else NachosHomeArrange.Kind.Fixed },
            withIds = { r, _ -> r },
            position = if (placed == null) null else { r -> if (r.collection) placed[r.id]?.position else positions[r.id] }
        ).map { it.id }
    }

    private val collections = listOf("nachos-services", "nachos-genres", "nachos-awards", "nachos-o-mine").map { R(it, collection = true) }

    @Test fun `ids and places are read`() {
        val layout = NachosHomeLayout.parse(json)!!
        assertEquals(listOf("nachos-o-mine" to 1, "nachos-genres" to 4), layout.collections!!.map { it.id to it.position })
        assertEquals("Family night", layout.collections!![0].title)
        assertEquals(listOf(0, 2), layout.rows.map { it.position })
    }

    @Test fun `each collection stands where it was put and the others are left out`() {
        assertEquals(listOf("continue", "for_you", "nachos-o-mine", "top_movies", "nachos-genres"),
            arrange(NachosHomeLayout.parse(json)!!, listOf(R("continue", content = false), R("for_you"), R("top_movies")) + collections))
    }

    @Test fun `a missing row above doesn't move it to the end`() {
        assertEquals(listOf("nachos-o-mine", "top_movies", "nachos-genres"),
            arrange(NachosHomeLayout.parse(json)!!, listOf(R("top_movies")) + collections))
    }

    @Test fun `all hidden shows none and never placed shows them as always`() {
        val hidden = NachosHomeLayout.parse("""{"rows":[{"key":"b1","type":"builtin","id":"for_you"},{"key":"c","type":"collection","id":"x","hidden":true}]}""")!!
        assertEquals(listOf("for_you"), arrange(hidden, listOf(R("for_you")) + collections))
        val before = NachosHomeLayout.parse("""{"rows":[{"key":"b1","type":"builtin","id":"for_you"}]}""")!!
        assertNull(before.collections)
        assertEquals(5, arrange(before, listOf(R("for_you")) + collections).size)
    }
}
