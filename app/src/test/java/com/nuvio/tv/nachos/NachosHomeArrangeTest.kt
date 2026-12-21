package com.nuvio.tv.nachos

import org.junit.Assert.assertEquals
import org.junit.Test

class NachosHomeArrangeTest {
    private data class R(val name: String, val ids: List<String> = emptyList(), val collection: Boolean = false, val ranked: Boolean = false)

    private fun run(rows: List<R>) = NachosHomeArrange.arrange(
        rows,
        kind = { if (it.collection) NachosHomeArrange.Kind.Collection else NachosHomeArrange.Kind.Content(it.ids, it.ranked) },
        withIds = { r, keep -> r.copy(ids = r.ids.filter { it in keep }) }
    )

    private fun ids(prefix: String, n: Int) = (1..n).map { "$prefix$it" }

    @Test fun collectionsSpreadBetweenRows() {
        val out = run(listOf(R("a", ids("a", 10)), R("b", ids("b", 10)), R("c", ids("c", 10)), R("d", ids("d", 10)),
            R("C1", collection = true), R("C2", collection = true), R("C3", collection = true)))
        assertEquals(listOf("a", "b", "C1", "c", "C2", "d", "C3"), out.map { it.name })
    }

    @Test fun mostlyRepeatedRowIsDropped() {
        val out = run(listOf(R("top100", ids("x", 20)), R("trending", ids("x", 15) + ids("y", 5))))
        assertEquals(listOf("top100"), out.map { it.name })
    }

    @Test fun fewRepeatsAreTakenOut() {
        val out = run(listOf(R("a", ids("x", 10)), R("b", ids("x", 2) + ids("y", 10))))
        assertEquals(ids("y", 10), out[1].ids)
    }

    @Test fun rankedRowKeepsEveryTitle() {
        val out = run(listOf(R("a", ids("x", 10)), R("top10", ids("x", 8) + ids("y", 2), ranked = true)))
        assertEquals(10, out[1].ids.size)
    }
}
