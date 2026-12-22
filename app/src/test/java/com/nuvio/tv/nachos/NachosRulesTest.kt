package com.nuvio.tv.nachos

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NachosRulesTest {
    @Test fun topTenRowsAreNumberedOneToTen() {
        assertEquals(1, nachosRank(true, 0))
        assertEquals(10, nachosRank(true, 9))
        assertNull(nachosRank(true, 10))
        assertNull(nachosRank(true, -1))
        assertNull(nachosRank(false, 0))
    }

    private fun tmdb(title: String, limit: Int? = null, top: String? = null, ranked: Boolean? = null) =
        com.nuvio.tv.domain.model.TmdbCollectionSource(com.nuvio.tv.domain.model.TmdbCollectionSourceType.DISCOVER, title, limit = limit, top = top, ranked = ranked)

    private fun card(id: String, ranked: Boolean? = null, vararg inside: com.nuvio.tv.domain.model.CollectionFolder) =
        com.nuvio.tv.domain.model.CollectionFolder(id, id, folders = inside.toList(), ranked = ranked)

    @Test fun aTopTenIsOneByItsMarkNeverByItsName() {
        assertFalse(nachosIsRanked(tmdb("Top 10 movies"), card("Top 10")))
        assertTrue(nachosIsRanked(tmdb("Hits", ranked = true), null))
        assertTrue(nachosIsRanked(tmdb("Hits"), card("c", ranked = true)))
        assertFalse(nachosIsRanked(tmdb("Hits", ranked = false), card("c", ranked = true)))
        // Lists from before the mark existed.
        assertTrue(nachosIsRanked(tmdb("Hits", limit = 10), card("c")))
        assertTrue(nachosIsRanked(tmdb("Hits", top = "netflix"), card("c")))
        assertFalse(nachosIsRanked(tmdb("Hits", limit = 10, ranked = false), card("c")))
        assertFalse(nachosIsRanked(tmdb("Hits", limit = 100), card("c")))
        assertFalse(nachosIsRanked(null, card("c", ranked = true)))
    }

    @Test fun aCardIsFoundInsideOtherCards() {
        val deep = card("deep")
        val all = listOf(card("a"), card("b", null, card("c", null, deep)))
        assertEquals(deep, nachosFindFolder(all, "deep"))
        assertNull(nachosFindFolder(all, "nowhere"))
    }

    @Test fun childrensRatingsAreAllowed() {
        listOf("G", "PG", "TV-Y", "TV-Y7", "TV-G", "TV-PG", "Rated PG", "6+", "ALL").forEach {
            assertTrue(it, NachosKidsRatings.allows(it))
            assertTrue(it, NachosKidsRatings.known(it))
        }
    }

    @Test fun adultRatingsAreBlockedAndKnown() {
        listOf("PG-13", "R", "TV-14", "TV-MA", "16+", "18", "NR").forEach {
            assertFalse(it, NachosKidsRatings.allows(it))
            assertTrue(it, NachosKidsRatings.known(it))
        }
    }

    @Test fun unknownLabelsAreLookedUpNotTrusted() {
        assertFalse(NachosKidsRatings.known("IL-Special"))
        assertFalse(NachosKidsRatings.allows(null))
        assertFalse(NachosKidsRatings.allows(" "))
    }

    @Test fun childrensGenresInEnglishAndHebrew() {
        assertTrue(NachosKidsRatings.kidsGenre(listOf("Drama", "Animation")))
        assertTrue(NachosKidsRatings.kidsGenre(listOf("משפחה")))
        assertFalse(NachosKidsRatings.kidsGenre(listOf("Horror", "Thriller")))
    }
}
