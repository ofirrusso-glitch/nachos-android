package com.nuvio.tv.nachos

import android.content.Context
import android.util.Log
import com.nuvio.tv.R
import com.nuvio.tv.core.tmdb.TmdbCollectionSourceResolver
import com.nuvio.tv.data.local.CollectionsDataStore
import com.nuvio.tv.domain.model.Collection
import com.nuvio.tv.domain.model.CollectionFolder
import com.nuvio.tv.domain.model.CollectionSource
import com.nuvio.tv.domain.model.FolderViewMode
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.model.TmdbCollectionFilters
import com.nuvio.tv.domain.model.TmdbCollectionMediaType
import com.nuvio.tv.domain.model.TmdbCollectionSort
import com.nuvio.tv.domain.model.TmdbCollectionSource
import com.nuvio.tv.domain.model.TmdbCollectionSourceType
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Nachos collections on Home: streaming services, genres, decades and awards. Each card opens
 * TMDB's titles for it in the app's language, narrowed to what's on the media server (see
 * TmdbCollectionSourceResolver). Added once per profile; a profile that removes one keeps it removed.
 *
 * TMDB numbers used: watch-provider ids (movies, US catalogue) and network ids (shows) of each
 * service, and TMDB's genre ids. Award cards use TMDB keywords found by name when they're added.
 */
@Singleton
class NachosCollections @Inject constructor(
    @ApplicationContext private val context: Context,
    private val store: CollectionsDataStore,
    private val resolver: TmdbCollectionSourceResolver,
    private val tmdbApi: com.nuvio.tv.data.remote.api.TmdbApi
) {
    private val prefs = context.getSharedPreferences("nachos_collections", Context.MODE_PRIVATE)
    private val lock = Mutex()
    /** Pictures already on a card, so two cards never share one. */
    private val usedArt = HashSet<String>()

    private val text get() = nachosLocalized(context)
    private fun s(id: Int) = text.getString(id)

    /**
     * A streaming service: TMDB watch-provider id (US catalogue), its own networks for shows (empty:
     * shows by watch provider too) and the card's logo file in the artwork set (null: a picture card).
     */
    private data class Service(val name: String, val image: String?, val providerId: Int, val networkIds: List<Int>)

    /** Artwork: the "Streaming Collections Logos" set, published for use in your own setups. */
    private val artBase = "https://gooseofftheinternet.gitlab.io/streaming-collections-logos/images/"

    private val services = listOf(
        Service("Netflix", "netflix", 8, listOf(213)),
        Service("Prime Video", "prime_video", 9, listOf(1024)),
        Service("Disney+", "disney_plus", 337, listOf(2739)),
        Service("HBO Max", "max", 1899, listOf(49, 3186)),
        Service("Apple TV", "apple_tv", 350, listOf(2552)),
        Service("Paramount+", "paramount_plus", 531, listOf(4330)),
        Service("Hulu", "hulu", 15, listOf(453)),
        Service("Peacock", "peacock", 386, listOf(3353)),
        Service("Shudder", null, 99, emptyList()),
        Service("Crunchyroll", null, 283, emptyList()),
        Service("MGM+", null, 34, emptyList()),
        Service("Discovery+", null, 520, emptyList())
    )

    /** In the app's language: Hebrew or English. */
    private fun t(en: String, he: String): String =
        if (text.resources.configuration.locales[0].language.let { it == "iw" || it == "he" }) he else en

    /** TMDB movie genre ids and show genre id (null: none of that kind), and the card's artwork. */
    private data class Genre(val title: Int, val image: String, val movie: String?, val tv: Int?)

    private val genres = listOf(
        Genre(R.string.nachos_genre_action, "action", "28", 10759),
        Genre(R.string.nachos_genre_comedy, "comedy", "35", 35),
        Genre(R.string.nachos_genre_drama, "drama", "18", 18),
        Genre(R.string.nachos_genre_thriller, "thriller", "53", null),
        Genre(R.string.nachos_genre_scifi_fantasy, "fantasy_sci_fi", "878|14", 10765),
        Genre(R.string.nachos_genre_horror, "horror", "27", null),
        Genre(R.string.nachos_genre_romance, "romance", "10749", null),
        Genre(R.string.nachos_genre_crime, "crime", "80", 80),
        Genre(R.string.nachos_genre_mystery, "mystery", "9648", 9648),
        Genre(R.string.nachos_genre_adventure, "adventure", "12", 10759),
        Genre(R.string.nachos_genre_animation, "animation", "16", 16),
        Genre(R.string.nachos_genre_family, "family", "10751", 10751),
        Genre(R.string.nachos_genre_documentary, "documentary", "99", 99),
        Genre(R.string.nachos_genre_history, "history", "36", null),
        Genre(R.string.nachos_genre_war, "war", "10752", 10768),
        Genre(R.string.nachos_genre_reality, "reality_tv", null, 10764)
    )

    private val ownerFile get() = java.io.File(context.filesDir, "nachos_owner_collections.json")

    /** Fingerprint of the owner's collections in use ("" = the built-in ones). */
    fun ownerVersion(): String = prefs.getString(KEY_OWNER_VERSION, "").orEmpty()

    /** Keeps the owner's collections (a Nuvio collections export) or, with null, goes back to the built-in ones. */
    fun setOwner(version: String, json: String?) {
        if (json.isNullOrBlank() || version.isEmpty()) {
            ownerFile.delete()
            prefs.edit().putString(KEY_OWNER_VERSION, "").apply()
            return
        }
        ownerFile.writeText(json)
        prefs.edit().putString(KEY_OWNER_VERSION, version).apply()
    }

    /** The owner's collections, with ids marked as Nachos' own and names in the app's language. */
    private fun ownerCollections(): List<Collection>? {
        if (ownerVersion().isEmpty()) return null
        val text = runCatching { ownerFile.readText() }.getOrNull() ?: return null
        val parsed = store.importFromJson(text)
        if (parsed.isEmpty()) return null
        return parsed.map { c ->
            c.copy(id = "${ID_PREFIX}o-${c.id}", title = localizedTitle(c.title))
        }
    }

    private fun localizedTitle(title: String): String = when (title.trim().lowercase()) {
        "streaming", "streaming services" -> s(R.string.nachos_collection_services)
        "genres" -> s(R.string.nachos_collection_genres)
        "decades" -> s(R.string.nachos_collection_decades)
        "awards" -> s(R.string.nachos_collection_awards)
        "studios" -> s(R.string.nachos_collection_studios)
        "themes" -> s(R.string.nachos_collection_themes)
        else -> title
    }

    /**
     * Puts the Nachos collections on the active profile: the owner's (from the dashboard) when
     * there are some, otherwise the built-in ones. Replaced only when that choice changes;
     * collections the person made themselves stay.
     */
    suspend fun ensure(profileId: Int) = lock.withLock {
        val ownerVersion = ownerVersion()
        val builtIn = BUILT_IN_TOKEN + if (NachosMdbList.enabled) "+mdb" else ""
        val token = if (ownerVersion.isNotEmpty()) "owner:$ownerVersion" else builtIn
        val key = "applied_p$profileId"
        if (prefs.getString(key, null) == token) return@withLock
        val owner = ownerCollections()
        if (owner == null && NachosKeys.tmdb.isBlank()) return@withLock
        val current = runCatching { store.getCurrentCollections() }.getOrNull()?.filterNot { it.id.startsWith(ID_PREFIX) }
            ?: return@withLock
        val mine = owner ?: run {
            usedArt.clear()
            val awards = runCatching { awardsCollection() }.getOrNull()
            val studios = runCatching { studiosCollection() }.getOrNull()
            val themes = runCatching { themesCollection() }.getOrNull()
            listOfNotNull(servicesCollection(), studios, genresCollection(), themes, awards, decadesCollection())
        }
        runCatching { store.setCollections(current + mine) }
            .onSuccess { prefs.edit().putString(key, if (owner == null) builtIn else token).apply() }
            .onFailure { Log.w(TAG, "Collections not added: ${it.javaClass.simpleName}") }
    }

    private fun discover(
        title: String,
        media: TmdbCollectionMediaType,
        filters: TmdbCollectionFilters,
        sort: TmdbCollectionSort = TmdbCollectionSort.POPULAR_DESC
    ) = TmdbCollectionSource(TmdbCollectionSourceType.DISCOVER, title, null, media, sort.value, filters)

    private fun folder(id: String, title: String, tint: Long, sources: List<CollectionSource>, art: String? = null) = CollectionFolder(
        id = "$ID_PREFIX$id",
        title = title,
        tileShape = PosterShape.LANDSCAPE,
        textCardTint = tint,
        // The card's artwork (and the picture at the top while the card is highlighted).
        heroBackdropUrl = art,
        sources = sources
    )

    /** A card that is a finished picture (logo or genre artwork with its name on it). */
    private fun imageFolder(id: String, title: String, image: String, sources: List<CollectionSource>) = CollectionFolder(
        id = "$ID_PREFIX$id",
        title = title,
        coverImageUrl = image,
        tileShape = PosterShape.LANDSCAPE,
        hideTitle = true,
        sources = sources
    )

    private val movies get() = s(R.string.nachos_tab_movies)
    private val shows get() = s(R.string.nachos_tab_shows)

    /** A wide picture for a card: the backdrop of the most popular well-known film that fits. */
    private suspend fun art(params: Map<String, String>, skip: Set<String>): String? = runCatching {
        tmdbApi.nachosList("discover/movie", params + mapOf(
            "api_key" to NachosKeys.tmdb, "sort_by" to "popularity.desc", "vote_count.gte" to "800", "include_adult" to "false"
        )).body()?.results.orEmpty()
            .mapNotNull { it.backdropPath }
            .firstOrNull { it !in skip }
    }.getOrNull()?.also { (skip as? MutableSet<String>)?.add(it) }?.let { "https://image.tmdb.org/t/p/w780$it" }

    private fun collection(id: String, title: Int, folders: List<CollectionFolder>) = Collection(
        id = "$ID_PREFIX$id",
        title = s(title),
        // Rows like Home, with a Movies / Shows switch at the top (FolderDetailViewModel).
        viewMode = FolderViewMode.FOLLOW_LAYOUT,
        showAllTab = false,
        folders = folders
    )

    private val today get() = java.time.LocalDate.now().toString()
    private val m = TmdbCollectionMediaType.MOVIE
    private val tv = TmdbCollectionMediaType.TV

    /**
     * The usual rows of a card, movies first then shows (the folder's Movies / Shows switch splits
     * them): popular, latest and top rated. A null filter leaves that kind out.
     */
    private fun standardRows(movieF: TmdbCollectionFilters?, tvF: TmdbCollectionFilters?, latest: Boolean = true): List<CollectionSource> = buildList {
        movieF?.let { f ->
            add(discover(movies, m, f))
            if (latest) add(discover(s(R.string.nachos_row_latest_movies), m,
                f.copy(releaseDateLte = f.releaseDateLte ?: today, voteCountGte = maxOf(f.voteCountGte ?: 0, 10)), TmdbCollectionSort.RELEASE_DATE_DESC))
            add(discover(s(R.string.nachos_row_toprated_movies), m, f.copy(voteCountGte = maxOf(f.voteCountGte ?: 0, 200)), TmdbCollectionSort.VOTE_AVERAGE_DESC))
        }
        tvF?.let { f ->
            add(discover(shows, tv, f))
            if (latest) add(discover(s(R.string.nachos_row_latest_shows), tv,
                f.copy(releaseDateLte = f.releaseDateLte ?: today), TmdbCollectionSort.FIRST_AIR_DATE_DESC))
            add(discover(s(R.string.nachos_row_toprated_shows), tv, f.copy(voteCountGte = maxOf(f.voteCountGte ?: 0, 100)), TmdbCollectionSort.VOTE_AVERAGE_DESC))
        }
    }

    /**
     * Each service: Movies and Shows, each with its Top 10 (Netflix: Netflix's own weekly Top 10;
     * the others: TMDB's most popular this week), the kids' Top 10, the latest, the top rated and
     * everything popular; shows also as the service's originals.
     */
    private suspend fun servicesCollection(): Collection {
        val netflixKids = if (!NachosMdbList.enabled) null else
            mdbRow(s(R.string.nachos_row_kids_top10_movies), "movie", "netflix kids top 10", listOf("netflix", "kids")) to
                mdbRow(s(R.string.nachos_row_kids_top10_shows), "show", "netflix kids top 10", listOf("netflix", "kids"))
        val folders = services.map { svc ->
            val movieF = TmdbCollectionFilters(withWatchProviders = svc.providerId.toString(), watchRegion = "US")
            val showF = if (svc.networkIds.isNotEmpty()) TmdbCollectionFilters(withNetworks = svc.networkIds.joinToString("|")) else movieF
            val chart = if (svc.image == "netflix") "netflix" else null
            val rows = listOf(
                discover(s(R.string.nachos_row_top10_movies), m, movieF).copy(top = chart, limit = 10),
                (if (chart != null) netflixKids?.first?.copy(limit = 10) else null)
                    ?: discover(s(R.string.nachos_row_kids_top10_movies), m, movieF.copy(withGenres = "10751")).copy(limit = 10),
                discover(s(R.string.nachos_row_latest_movies), m, movieF.copy(releaseDateLte = today, voteCountGte = 10), TmdbCollectionSort.RELEASE_DATE_DESC),
                discover(s(R.string.nachos_row_toprated_movies), m, movieF.copy(voteCountGte = 300), TmdbCollectionSort.VOTE_AVERAGE_DESC),
                discover(movies, m, movieF),
                discover(s(R.string.nachos_row_top10_shows), tv, showF).copy(top = chart, limit = 10),
                (if (chart != null) netflixKids?.second?.copy(limit = 10) else null)
                    ?: discover(s(R.string.nachos_row_kids_top10_shows), tv, showF.copy(withGenres = "10762|16")).copy(limit = 10),
                discover(s(R.string.nachos_row_latest_shows), tv, showF.copy(releaseDateLte = today), TmdbCollectionSort.FIRST_AIR_DATE_DESC),
                discover(s(R.string.nachos_row_toprated_shows), tv, showF.copy(voteCountGte = 150), TmdbCollectionSort.VOTE_AVERAGE_DESC),
                discover(s(R.string.nachos_row_originals), tv, showF)
            )
            if (svc.image != null) imageFolder("svc_${svc.providerId}", svc.name, "${artBase}streaming_services/${svc.image}.jpg", rows)
            else folder("svc_${svc.providerId}", svc.name, 0xFF1C1C22, rows,
                art = art(mapOf("with_watch_providers" to svc.providerId.toString(), "watch_region" to "US"), usedArt))
        } + israeliFolder()
        return collection("services", R.string.nachos_collection_services, folders)
    }

    /**
     * Israeli TV: the Israel TV add-on's own rows (Kan 11, Reshet 13, Kan Kids, Kan Archive), whose
     * episodes it plays itself; TMDB's Israeli titles on the server follow.
     */
    private fun israeliFolder(): CollectionFolder {
        val israel = listOf("iltv_kan11", "iltv_reshet13", "iltv_kankids", "iltv_kanarchive").map { id ->
            com.nuvio.tv.domain.model.AddonCatalogCollectionSource(addonId = ISRAEL_TV_ID, type = "series", catalogId = id)
        }
        return folder("svc_israel", s(R.string.nachos_collection_israeli), 0xFF0038B8, israel +
            standardRows(TmdbCollectionFilters(withOriginCountry = "IL"), TmdbCollectionFilters(withOriginCountry = "IL")))
    }

    /** Studios by their TMDB company ids; each card's picture is the studio's most popular film. */
    private suspend fun studiosCollection(): Collection {
        data class Studio(val id: String, val name: String, val companies: String, val shows: Boolean = true)
        val studios = listOf(
            Studio("marvel", "Marvel", "420"),
            Studio("dc", "DC", "9993|128064|184898"),
            Studio("a24", "A24", "41077"),
            Studio("pixar", "Pixar", "3"),
            Studio("disney_animation", t("Disney Animation", "אנימציה של דיסני"), "6125", shows = false),
            Studio("ghibli", t("Studio Ghibli", "סטודיו ג׳יבלי"), "10342", shows = false),
            Studio("lucasfilm", "Lucasfilm", "1"),
            Studio("warner", "Warner Bros.", "174"),
            Studio("blumhouse", "Blumhouse", "3172"),
            Studio("universal", "Universal", "33"),
            Studio("sony", "Sony Pictures", "34|5"),
            Studio("paramount", "Paramount", "4")
        )
        val mcu = mdbRow(t("Marvel Cinematic Universe", "היקום הקולנועי של מארוול"), "movie", "marvel cinematic universe", listOf("marvel cinematic universe"))
        val folders = studios.map { st ->
            val f = TmdbCollectionFilters(withCompanies = st.companies)
            val extra = if (st.id == "marvel") listOfNotNull(mcu) else emptyList()
            folder("studio_${st.id}", st.name, 0xFF1C1C22, extra + standardRows(f, if (st.shows) f else null),
                art = art(mapOf("with_companies" to st.companies), usedArt))
        }
        return collection("studios", R.string.nachos_collection_studios, folders)
    }

    /** Genre cards: the artwork with the genre's name written on it in the app's language. */
    private suspend fun genresCollection(): Collection {
        val base = genres.map { g ->
            folder("genre_${g.image}", s(g.title), 0xFF1C1C22, art = "${artBase}genres/${g.image}.png", sources = standardRows(
                g.movie?.let { TmdbCollectionFilters(withGenres = it, voteCountGte = 50) },
                g.tv?.let { TmdbCollectionFilters(withGenres = it.toString(), voteCountGte = 20) }
            ))
        }
        data class Extra(val id: String, val title: String, val movie: TmdbCollectionFilters?, val show: TmdbCollectionFilters?)
        val extras = mutableListOf(
            Extra("romcom", t("Romantic comedy", "קומדיה רומנטית"), TmdbCollectionFilters(withGenres = "10749,35", voteCountGte = 50), null),
            Extra("western", t("Westerns", "מערבונים"), TmdbCollectionFilters(withGenres = "37", voteCountGte = 30), TmdbCollectionFilters(withGenres = "37")),
            Extra("music", t("Musicals & music", "מחזות זמר ומוזיקה"), TmdbCollectionFilters(withGenres = "10402", voteCountGte = 30), null),
            Extra("anime", t("Anime", "אנימה"), TmdbCollectionFilters(withGenres = "16", withOriginalLanguage = "ja", voteCountGte = 30),
                TmdbCollectionFilters(withGenres = "16", withOriginalLanguage = "ja")),
            Extra("kdrama", t("K-Drama", "דרמה קוריאנית"), null, TmdbCollectionFilters(withGenres = "18", withOriginalLanguage = "ko")),
            Extra("bollywood", t("Bollywood", "בוליווד"), TmdbCollectionFilters(withOriginalLanguage = "hi", voteCountGte = 30),
                TmdbCollectionFilters(withOriginalLanguage = "hi"))
        )
        // Genres TMDB doesn't have, through its keywords (looked up by name, so no numbers are guessed).
        keyword("sport")?.let { extras += Extra("sports", t("Sports", "ספורט"), TmdbCollectionFilters(withKeywords = it), TmdbCollectionFilters(withKeywords = it)) }
        keyword("spy")?.let { extras += Extra("spy", t("Spy thrillers", "ריגול"), TmdbCollectionFilters(withKeywords = it), TmdbCollectionFilters(withKeywords = it)) }
        val more = extras.map { e ->
            val params = (e.movie ?: e.show)!!.let { f -> listOfNotNull(f.withGenres?.let { "with_genres" to it }, f.withOriginalLanguage?.let { "with_original_language" to it },
                f.withKeywords?.let { "with_keywords" to it }).toMap() }
            folder("genre_${e.id}", e.title, 0xFF1C1C22, standardRows(e.movie, e.show), art = art(params, usedArt))
        }
        return collection("genres", R.string.nachos_collection_genres, base + more)
    }

    /** A row from a public MDBList list found by name (null without a key or a matching list). */
    private suspend fun mdbRow(title: String, kind: String, query: String, mustHave: List<String>, mustNotHave: List<String> = emptyList()): TmdbCollectionSource? {
        val id = NachosMdbList.findList(context, query, kind, mustHave, mustNotHave) ?: return null
        return discover(title, if (kind == "show") tv else m, TmdbCollectionFilters()).copy(mdbList = id)
    }

    /** The id of the TMDB keyword with exactly this name (or the first that starts with it). */
    private suspend fun keyword(name: String): String? {
        val found = runCatching { resolver.searchKeywords(name) }.getOrDefault(emptyMap())
        return (found.entries.firstOrNull { it.value.equals(name, true) }
            ?: found.entries.firstOrNull { it.value.startsWith(name, true) })?.key?.toString()
    }

    /** Themes: TMDB keywords found by name; a theme with no keyword is left out. */
    private suspend fun themesCollection(): Collection {
        data class Theme(val id: String, val title: String, val keyword: String, val shows: Boolean = true)
        val themes = listOf(
            Theme("twist", t("Plot twists", "טוויסטים בעלילה"), "plot twist", shows = false),
            Theme("mind", t("Mind-bending", "מותחנים פסיכולוגיים"), "psychological thriller"),
            Theme("heist", t("Heist", "שוד"), "heist"),
            Theme("time_travel", t("Time travel", "מסע בזמן"), "time travel"),
            Theme("superhero", t("Superheroes", "גיבורי על"), "superhero"),
            Theme("zombie", t("Zombies", "זומבים"), "zombie"),
            Theme("apocalypse", t("Apocalypse", "אפוקליפסה"), "post-apocalyptic future"),
            Theme("serial_killer", t("Serial killers", "רוצחים סדרתיים"), "serial killer"),
            Theme("whodunit", t("Whodunit", "מי עשה את זה"), "whodunit"),
            Theme("time_loop", t("Time loop", "לולאת זמן"), "time loop", shows = false),
            Theme("space", t("Outer space", "החלל"), "outer space"),
            Theme("true_crime", t("True crime", "פשע אמיתי"), "true crime")
        )
        val fromLists = if (!NachosMdbList.enabled) emptyList() else listOfNotNull(
            mdbRow(t("Mind-bending", "מסובבי מוח"), "movie", "mindfuck movies", listOf("mindf")),
            mdbRow(t("Plot twists", "טוויסטים בעלילה"), "movie", "plot twist movies", listOf("twist"))
        ).map { row ->
            folder("theme_list_${row.mdbList}", row.title, 0xFF1C1C22, listOf(row), art = art(emptyMap(), usedArt))
        }
        val folders = fromLists + themes.mapNotNull { th ->
            if (fromLists.isNotEmpty() && th.id in setOf("twist", "mind")) return@mapNotNull null
            val k = keyword(th.keyword) ?: return@mapNotNull null
            val f = TmdbCollectionFilters(withKeywords = k)
            folder("theme_${th.id}", th.title, 0xFF1C1C22, standardRows(f, if (th.shows) f else null, latest = false),
                art = art(mapOf("with_keywords" to k), usedArt))
        } + listOf(
            folder("theme_modern_horror", t("Modern horror", "אימה מודרנית"), 0xFF1C1C22, listOf(
                discover(movies, m, TmdbCollectionFilters(withGenres = "27", releaseDateGte = "2010-01-01", voteCountGte = 500)),
                discover(s(R.string.nachos_row_toprated_movies), m, TmdbCollectionFilters(withGenres = "27", releaseDateGte = "2010-01-01", voteCountGte = 500), TmdbCollectionSort.VOTE_AVERAGE_DESC)
            ), art = art(mapOf("with_genres" to "27", "primary_release_date.gte" to "2010-01-01"), usedArt)),
            folder("theme_horror_classics", t("Horror classics", "קלאסיקות אימה"), 0xFF1C1C22, listOf(
                discover(movies, m, TmdbCollectionFilters(withGenres = "27", releaseDateLte = "1989-12-31", voteCountGte = 300), TmdbCollectionSort.VOTE_COUNT_DESC),
                discover(s(R.string.nachos_row_toprated_movies), m, TmdbCollectionFilters(withGenres = "27", releaseDateLte = "1989-12-31", voteCountGte = 300), TmdbCollectionSort.VOTE_AVERAGE_DESC)
            ), art = art(mapOf("with_genres" to "27", "primary_release_date.lte" to "1989-12-31"), usedArt))
        )
        return collection("themes", R.string.nachos_collection_themes, folders)
    }

    /** The wide picture of one well-known title (for the award cards). */
    private suspend fun backdropOf(kind: String, id: Int): String? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        runCatching {
            val c = java.net.URL("https://api.themoviedb.org/3/$kind/$id?api_key=${java.net.URLEncoder.encode(NachosKeys.tmdb, "UTF-8")}").openConnection() as java.net.HttpURLConnection
            try {
                c.connectTimeout = 6_000
                c.readTimeout = 8_000
                if (c.responseCode != 200) null
                else org.json.JSONObject(c.inputStream.bufferedReader().use { it.readText() }).optString("backdrop_path")
                    .takeIf { it.startsWith("/") }?.let { "https://image.tmdb.org/t/p/w780$it" }
            } finally { c.disconnect() }
        }.getOrNull()
    }

    /** Decades: popular and top rated of each, movies and shows. */
    private suspend fun decadesCollection(): Collection {
        val decades = listOf(2020, 2010, 2000, 1990, 1980, 1970, 1960)
        val folders = decades.map { start ->
            val f = TmdbCollectionFilters(releaseDateGte = "$start-01-01", releaseDateLte = "${start + 9}-12-31", voteCountGte = 100)
            folder("decade_$start", text.getString(R.string.nachos_decade, start), 0xFF1C1C22,
                art = art(mapOf("primary_release_date.gte" to "$start-01-01", "primary_release_date.lte" to "${start + 9}-12-31"), usedArt),
                sources = listOf(
                    discover(movies, m, f, TmdbCollectionSort.VOTE_COUNT_DESC),
                    discover(s(R.string.nachos_row_toprated_movies), m, f.copy(voteCountGte = 300), TmdbCollectionSort.VOTE_AVERAGE_DESC),
                    discover(shows, tv, f.copy(voteCountGte = 50), TmdbCollectionSort.VOTE_COUNT_DESC),
                    discover(s(R.string.nachos_row_toprated_shows), tv, f.copy(voteCountGte = 100), TmdbCollectionSort.VOTE_AVERAGE_DESC)
                ))
        } + folder("decade_1950", t("1950s & before", "שנות ה־50 ולפני"), 0xFF1C1C22,
            art = art(mapOf("primary_release_date.lte" to "1959-12-31"), usedArt), sources = listOf(
                discover(movies, m, TmdbCollectionFilters(releaseDateLte = "1959-12-31", voteCountGte = 100), TmdbCollectionSort.VOTE_COUNT_DESC),
                discover(s(R.string.nachos_row_toprated_movies), m, TmdbCollectionFilters(releaseDateLte = "1959-12-31", voteCountGte = 300), TmdbCollectionSort.VOTE_AVERAGE_DESC)
            ))
        return collection("decades", R.string.nachos_collection_decades, folders)
    }

    /**
     * Awards: TMDB keywords whose names match each award (looked up by name now, so no numbers are
     * guessed), plus "Critically acclaimed" from TMDB's ratings. Awards with no matching keyword are left out.
     */
    private suspend fun awardsCollection(): Collection {
        // Each card's picture: a famous winner (The Godfather, La La Land, Pulp Fiction, Breaking Bad…).
        data class Award(val id: String, val title: String, val queries: List<String>, val mustHave: List<String>, val artKind: String, val artId: Int, val shows: Boolean)
        val awards = listOf(
            Award("oscar", s(R.string.nachos_award_oscar), listOf("oscar", "academy award"), listOf("oscar", "academy award"), "movie", 238, false),
            Award("globe", s(R.string.nachos_award_globe), listOf("golden globe"), listOf("golden globe"), "movie", 313369, true),
            Award("cannes", s(R.string.nachos_award_cannes), listOf("palme d'or", "cannes"), listOf("palme", "cannes"), "movie", 680, false),
            Award("bafta", "BAFTA", listOf("bafta"), listOf("bafta"), "movie", 120467, false),
            Award("emmy", s(R.string.nachos_award_emmy), listOf("emmy"), listOf("emmy"), "tv", 1396, true),
            Award("venice", t("Venice Film Festival", "פסטיבל ונציה"), listOf("golden lion", "venice film festival"), listOf("golden lion", "venice"), "movie", 504608, false),
            Award("berlin", t("Berlinale", "פסטיבל ברלין"), listOf("golden bear", "berlin international film festival"), listOf("golden bear", "berlin"), "movie", 77338, false),
            Award("sundance", t("Sundance", "סאנדנס"), listOf("sundance"), listOf("sundance"), "movie", 244786, false)
        )
        // With an MDBList key: the winners of each category, from public lists.
        val lists: Map<String, List<TmdbCollectionSource>> = if (!NachosMdbList.enabled) emptyMap() else mapOf(
            "oscar" to listOfNotNull(
                mdbRow(t("Best Picture winners", "זוכי הסרט הטוב ביותר"), "movie", "oscar best picture winners", listOf("best picture", "winner")),
                mdbRow(t("Best Picture nominees", "מועמדי הסרט הטוב ביותר"), "movie", "oscar best picture nominees", listOf("best picture", "nomin")),
                mdbRow(t("Best Director", "הבימוי הטוב ביותר"), "movie", "oscar best director", listOf("oscar", "director")),
                mdbRow(t("Best Actor", "השחקן הטוב ביותר"), "movie", "oscar best actor", listOf("oscar", "best actor"), listOf("supporting")),
                mdbRow(t("Best Actress", "השחקנית הטובה ביותר"), "movie", "oscar best actress", listOf("oscar", "best actress"), listOf("supporting")),
                mdbRow(t("Best Supporting Actor", "שחקן המשנה הטוב ביותר"), "movie", "oscar best supporting actor", listOf("oscar", "supporting actor")),
                mdbRow(t("Best Supporting Actress", "שחקנית המשנה הטובה ביותר"), "movie", "oscar best supporting actress", listOf("oscar", "supporting actress")),
                mdbRow(t("Best Original Screenplay", "התסריט המקורי הטוב ביותר"), "movie", "oscar best original screenplay", listOf("oscar", "original screenplay")),
                mdbRow(t("Best Adapted Screenplay", "התסריט המעובד הטוב ביותר"), "movie", "oscar best adapted screenplay", listOf("oscar", "adapted screenplay")),
                mdbRow(t("Best Animated Feature", "סרט האנימציה הטוב ביותר"), "movie", "oscar best animated feature", listOf("oscar", "animated")),
                mdbRow(t("Best International Feature", "הסרט הבינלאומי הטוב ביותר"), "movie", "oscar best international feature", listOf("oscar", "international")),
                mdbRow(t("Best Cinematography", "הצילום הטוב ביותר"), "movie", "oscar best cinematography", listOf("oscar", "cinematography")),
                mdbRow(t("Best Visual Effects", "האפקטים החזותיים הטובים ביותר"), "movie", "oscar best visual effects", listOf("oscar", "visual effects"))
            ),
            "globe" to listOfNotNull(
                mdbRow(t("Best Picture – Drama", "הסרט הטוב ביותר – דרמה"), "movie", "golden globe best motion picture drama", listOf("golden globe", "drama")),
                mdbRow(t("Best Picture – Musical or Comedy", "הסרט הטוב ביותר – קומדיה או מחזמר"), "movie", "golden globe best motion picture musical comedy", listOf("golden globe", "comedy")),
                mdbRow(t("Best TV Drama", "סדרת הדרמה הטובה ביותר"), "show", "golden globe best television series drama", listOf("golden globe", "drama")),
                mdbRow(t("Best TV Comedy", "סדרת הקומדיה הטובה ביותר"), "show", "golden globe best television series comedy", listOf("golden globe", "comedy"))
            ),
            "cannes" to listOfNotNull(mdbRow(t("Palme d'Or winners", "זוכי דקל הזהב"), "movie", "palme d'or winners", listOf("palme"))),
            "bafta" to listOfNotNull(mdbRow(t("Best Film winners", "זוכי הסרט הטוב ביותר"), "movie", "bafta best film", listOf("bafta"))),
            "emmy" to listOfNotNull(
                mdbRow(t("Outstanding Drama Series", "סדרת הדרמה המצטיינת"), "show", "emmy outstanding drama series", listOf("emmy", "drama")),
                mdbRow(t("Outstanding Comedy Series", "סדרת הקומדיה המצטיינת"), "show", "emmy outstanding comedy series", listOf("emmy", "comedy"))
            ),
            "venice" to listOfNotNull(mdbRow(t("Golden Lion winners", "זוכי אריה הזהב"), "movie", "golden lion winners", listOf("golden lion"))),
            "berlin" to listOfNotNull(mdbRow(t("Golden Bear winners", "זוכי דב הזהב"), "movie", "golden bear winners", listOf("golden bear"))),
            "sundance" to listOfNotNull(mdbRow(t("Grand Jury Prize", "פרס חבר השופטים"), "movie", "sundance grand jury prize", listOf("sundance")))
        )
        val folders = awards.mapNotNull { a ->
            lists[a.id]?.takeIf { it.isNotEmpty() }?.let { rows ->
                return@mapNotNull folder("award_${a.id}", a.title, 0xFF1C1C22,
                    art = backdropOf(a.artKind, a.artId) ?: art(emptyMap(), usedArt), sources = rows)
            }
            val ids = a.queries.flatMap { q -> runCatching { resolver.searchKeywords(q) }.getOrDefault(emptyMap()).entries }
                .filter { (_, name) -> a.mustHave.any { name.contains(it, ignoreCase = true) } }
                .map { it.key }.distinct().take(6)
            if (ids.isEmpty()) return@mapNotNull null
            val f = TmdbCollectionFilters(withKeywords = ids.joinToString("|"))
            folder("award_${a.id}", a.title, 0xFF1C1C22,
                art = backdropOf(a.artKind, a.artId) ?: art(mapOf("with_keywords" to ids.joinToString("|")), usedArt),
                sources = standardRows(f, if (a.shows) f else null, latest = false))
        } + folder("award_acclaimed", s(R.string.nachos_award_acclaimed), 0xFF1C1C22, art = backdropOf("movie", 424) ?: art(mapOf("vote_average.gte" to "8.2"), usedArt), sources = listOf(
            discover(movies, m, TmdbCollectionFilters(voteAverageGte = 8.0, voteCountGte = 3000), TmdbCollectionSort.VOTE_AVERAGE_DESC),
            discover(shows, tv, TmdbCollectionFilters(voteAverageGte = 8.2, voteCountGte = 1000), TmdbCollectionSort.VOTE_AVERAGE_DESC)
        ))
        return collection("awards", R.string.nachos_collection_awards, folders)
    }

    companion object {
        private const val TAG = "NachosCollections"
        const val ID_PREFIX = "nachos-"
        private const val KEY_OWNER_VERSION = "owner_version"
        private const val BUILT_IN_TOKEN = "builtin:v6"
        const val ISRAEL_TV_ID = "io.github.israeltv2.israel-tv"
    }
}
