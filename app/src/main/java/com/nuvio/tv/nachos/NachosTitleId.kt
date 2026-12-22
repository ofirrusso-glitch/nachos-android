package com.nuvio.tv.nachos

/**
 * Which title an id the app uses stands for: "tt0903747", "tt0903747:2:5", "tmdb:1396",
 * "tmdb:1396:2:5", "movie:tmdb:603"… A collection, the search and "Picked for you" open titles by
 * their TMDB number, a media server or an add-on by IMDb, and both have to mean the same thing for
 * subtitles and for the history.
 */
data class NachosTitleId(val imdb: String?, val tmdb: Int?, val season: Int? = null, val episode: Int? = null) {
    companion object {
        private val IMDB = Regex("(?:^|:)(tt\\d{5,10})(?::(\\d{1,5}):(\\d{1,5}))?(?=$|:)")
        private val TMDB = Regex("(?:^|:)tmdb:(?:movie:|series:|tv:)?(\\d{1,10})(?::(\\d{1,5}):(\\d{1,5}))?(?=$|:)")

        private fun one(id: String): NachosTitleId? {
            IMDB.find(id)?.let { m -> return NachosTitleId(m.groupValues[1], null, m.groupValues[2].toIntOrNull(), m.groupValues[3].toIntOrNull()) }
            TMDB.find(id)?.let { m -> return NachosTitleId(null, m.groupValues[1].toIntOrNull(), m.groupValues[2].toIntOrNull(), m.groupValues[3].toIntOrNull()) }
            return null
        }

        /** The title's own id, and the season and number from the episode's. Null when neither is known. */
        fun of(id: String?, videoId: String? = null, season: Int? = null, episode: Int? = null): NachosTitleId? {
            val title = id?.let(::one)
            val video = videoId?.let(::one)
            val base = title ?: video ?: return null
            // An episode's own id names the show, so the two can complete each other.
            return NachosTitleId(
                imdb = title?.imdb ?: video?.imdb,
                tmdb = title?.tmdb ?: video?.tmdb,
                season = season ?: video?.season ?: base.season,
                episode = episode ?: video?.episode ?: base.episode
            )
        }
    }
}
