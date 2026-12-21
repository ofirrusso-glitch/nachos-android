package com.nuvio.tv.nachos

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NachosRulesTest {
    @Test fun topTenRowsAreNumberedOneToTen() {
        val key = "tmdb|tmdb_discover_movie_popularity_desc_ab12_top10_chart_netflix"
        assertEquals(1, nachosRank(key, 0))
        assertEquals(10, nachosRank(key, 9))
        assertNull(nachosRank(key, 10))
    }

    @Test fun topHundredHomeRowsHaveNoNumbers() {
        assertNull(nachosRank("nachos.home|nachos-home://tmdb|movie|top100_movies", 0))
        assertNull(nachosRank("nachos.home|nachos-home://tmdb|series|top100_series", 5))
        assertNull(nachosRank("tmdb|tmdb_discover_movie_x_top100", 0))
    }

    @Test fun otherRowsHaveNoNumbers() {
        assertNull(nachosRank("nachos.home|nachos-home://tmdb|movie|trending_movies", 0))
        assertNull(nachosRank("tmdb|tmdb_discover_movie_vote_average_desc_ab12", 3))
        assertNull(nachosRank("x_top10", -1))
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
