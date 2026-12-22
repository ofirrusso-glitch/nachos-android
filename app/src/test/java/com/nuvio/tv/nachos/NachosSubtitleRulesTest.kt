package com.nuvio.tv.nachos

import com.nuvio.tv.domain.model.Subtitle
import com.nuvio.tv.nachos.NachosSubtitleRules.Chosen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NachosSubtitleRulesTest {
    private fun sub(id: String, suitable: Boolean? = null, own: Boolean = false) =
        Subtitle(id = id, url = "https://x/$id", lang = "he", addonName = "Nachos", addonLogo = null, isStreamProvided = own, suitable = suitable)

    @Test fun `only one that belongs to the file is shown unasked`() {
        assertTrue(NachosSubtitleRules.mayShowUnasked(sub("nachos:wz:1", true), hebrew = true))
        assertFalse(NachosSubtitleRules.mayShowUnasked(sub("nachos:wz:1", false), hebrew = true))
        assertFalse(NachosSubtitleRules.mayShowUnasked(sub("telegram:1:2", false), hebrew = true))
        assertTrue(NachosSubtitleRules.mayShowUnasked(sub("server", own = true), hebrew = true))
        assertFalse("an add-on's, unchecked", NachosSubtitleRules.mayShowUnasked(sub("addon"), hebrew = true))
        assertTrue("other languages as before", NachosSubtitleRules.mayShowUnasked(sub("addon"), hebrew = false))
        assertTrue("older backend", NachosSubtitleRules.mayShowUnasked(sub("nachos:wz:1"), hebrew = true))
    }

    @Test fun `try another goes down the list once`() {
        val list = listOf(sub("a"), sub("b"), sub("c"))
        assertEquals("b", NachosSubtitleRules.next(list, "a", setOf("a"))?.id)
        assertEquals("c", NachosSubtitleRules.next(list, "b", setOf("a", "b"))?.id)
        assertNull(NachosSubtitleRules.next(list, "c", setOf("a", "b", "c")))
    }

    @Test fun `only the last subtitle that was watched is kept`() {
        val chosen = Chosen()
        chosen.choose(Chosen.Pick(sub("a"), "f.mkv", null))
        chosen.watched(120_000, "a")
        chosen.choose(Chosen.Pick(sub("b"), "f.mkv", null))
        chosen.watched(5_000, "b")
        chosen.choose(Chosen.Pick(sub("c"), "f.mkv", null))
        chosen.watched(60_000, "c")
        assertEquals("c", chosen.keep()?.subtitle?.id)
        assertNull("given once", chosen.keep())
    }

    @Test fun `passed over, too short, or switched off keeps nothing`() {
        val chosen = Chosen()
        chosen.choose(Chosen.Pick(sub("a"), "f.mkv", null))
        chosen.watched(300_000, "a")
        chosen.choose(Chosen.Pick(sub("b"), "f.mkv", null))
        chosen.watched(55_000, "b")
        chosen.watched(60_000, "something else on the screen")
        assertNull(chosen.keep())
        chosen.choose(Chosen.Pick(sub("a"), "f.mkv", null))
        chosen.watched(300_000, "a")
        chosen.choose(null)
        assertNull(chosen.keep())
    }
}
