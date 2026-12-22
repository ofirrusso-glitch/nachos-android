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
 * Nachos collections on Home: streaming services, studios, genres, themes, awards and decades.
 * Every card uses one artwork set made for these cards (Xperience's covers, listed in
 * assets/nachos_collection_art.json) shown whole; a card without artwork there is not added.
 * Each card opens TMDB's titles for it in the app's language, narrowed to what's on the media
 * server (TmdbCollectionSourceResolver), with a Movies / Shows switch.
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

    private val text get() = nachosLocalized(context)
    private fun s(id: Int) = text.getString(id)

    /** In the app's language: Hebrew or English. */
    private fun t(en: String, he: String): String =
        if (text.resources.configuration.locales[0].language.let { it == "iw" || it == "he" }) he else en

    private data class Art(val cover: String, val backdrop: String?, val logo: String?, val gif: String?)

    /** The artwork set: key ("streaming_services.netflix") → cover, wide picture and title logo. */
    private val artwork: Map<String, Art> by lazy {
        runCatching {
            val json = org.json.JSONObject(context.assets.open("nachos_collection_art.json").bufferedReader().use { it.readText() })
            json.keys().asSequence().associateWith { k ->
                val o = json.getJSONObject(k)
                Art(o.getString("cover"), o.optString("backdrop").ifBlank { null }, o.optString("logo").ifBlank { null },
                    o.optString("gif").ifBlank { null })
            }
        }.getOrElse {
            Log.w(TAG, "Artwork list not read: ${it.javaClass.simpleName}")
            emptyMap()
        }
    }

    /** A card with its artwork; null (left out) when the set has no artwork for it or it has no rows. */
    private fun card(art: String, id: String, title: String, sources: List<CollectionSource>): CollectionFolder? {
        val a = artwork[art] ?: return null
        if (sources.isEmpty()) return null
        return CollectionFolder(
            id = "$ID_PREFIX$id",
            title = title,
            coverImageUrl = a.cover,
            heroBackdropUrl = a.backdrop,
            titleLogoUrl = a.logo,
            tileShape = PosterShape.LANDSCAPE,
            hideTitle = true,
            // The moving version of the artwork while the card is highlighted.
            focusGifUrl = a.gif,
            focusGifEnabled = a.gif != null,
            sources = sources
        )
    }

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
        val inLanguage = runCatching { NachosWords.collectionsIn(text, nachosAppLanguage()) }.getOrDefault(text)
        val parsed = store.importFromJson(inLanguage)
        if (parsed.isEmpty()) return null
        return parsed.map { c ->
            c.copy(id = "$OWNER_PREFIX${c.id}", title = localizedTitle(c.title))
        }
    }

    /** How many of the owner's cards this TV can open, and the names of those it can't. */
    fun ownerShown(installedAddons: Set<String>): Pair<Int, List<String>> {
        val missing = mutableListOf<String>()
        var cards = 0
        fun opens(s: CollectionSource): Boolean = s !is com.nuvio.tv.domain.model.AddonCatalogCollectionSource || s.addonId in installedAddons
        fun look(folders: List<CollectionFolder>, under: String) {
            for (f in folders) {
                if (f.folders.isNotEmpty() || f.sources.any(::opens)) cards++ else missing += "$under › ${f.title}"
                look(f.folders, f.title)
            }
        }
        ownerCollections().orEmpty().forEach { look(it.folders, it.title) }
        return cards to missing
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
        val language = "@" + nachosAppLanguage() // names are kept in the app's language
        val builtIn = BUILT_IN_TOKEN + (if (NachosMdbList.enabled) "+mdb" else "") + language
        // The owner's own replace the built-in ones, except those given a place on Home in the dashboard.
        val keep = if (ownerVersion.isEmpty()) emptySet() else NachosKeys.homeLayout.value?.collections.orEmpty()
            .map { it.id }.filterNot { it.startsWith(OWNER_PREFIX) }.toSet()
        val token = if (ownerVersion.isEmpty()) builtIn
            else "owner2:$ownerVersion$language" + if (keep.isEmpty()) "" else "+$builtIn:${keep.sorted().joinToString(",")}"
        val key = "applied_p$profileId"
        if (prefs.getString(key, null) == token) return@withLock
        val owner = ownerCollections()
        if ((owner == null || keep.isNotEmpty()) && NachosKeys.tmdb.isBlank()) return@withLock
        val current = runCatching { store.getCurrentCollections() }.getOrNull()?.filterNot { it.id.startsWith(ID_PREFIX) }
            ?: return@withLock
        suspend fun ofTheApp(id: String, make: suspend () -> Collection): Collection? =
            if (owner != null && "$ID_PREFIX$id" !in keep) null else runCatching { make() }.getOrNull()
        val mine = owner.orEmpty() + listOfNotNull(
            ofTheApp("services") { servicesCollection() },
            ofTheApp("studios") { studiosCollection() },
            ofTheApp("genres") { genresCollection() },
            ofTheApp("themes") { themesCollection() },
            ofTheApp("awards") { awardsCollection() },
            ofTheApp("decades") { decadesCollection() }
        ).filter { it.folders.isNotEmpty() }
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

    private fun collection(id: String, title: Int, folders: List<CollectionFolder?>) = Collection(
        id = "$ID_PREFIX$id",
        title = s(title),
        // Rows like Home, with a Movies / Shows switch at the top (FolderDetailViewModel).
        viewMode = FolderViewMode.FOLLOW_LAYOUT,
        showAllTab = false,
        folders = folders.filterNotNull()
    )

    private val movies get() = s(R.string.nachos_tab_movies)
    private val shows get() = s(R.string.nachos_tab_shows)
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

    /** A TMDB company id by its exact name ("Netflix"), looked up now so no numbers are guessed. */
    private suspend fun company(vararg names: String): String? {
        val ids = names.mapNotNull { name ->
            runCatching { resolver.searchCompanies(name) }.getOrDefault(emptyList())
                .firstOrNull { it.name.equals(name, ignoreCase = true) }?.id
        }.distinct()
        return ids.takeIf { it.isNotEmpty() }?.joinToString("|")
    }

    /**
     * A streaming service: TMDB watch-provider id (US catalogue), its own networks for shows (empty:
     * shows by watch provider too), the TMDB company names of its own films, and its artwork key.
     */
    private data class Service(val name: String, val art: String, val providerId: Int, val networkIds: List<Int>, val studios: List<String>)

    private val services = listOf(
        Service("Netflix", "netflix", 8, listOf(213), listOf("Netflix")),
        Service("Prime Video", "prime_video", 9, listOf(1024), listOf("Amazon MGM Studios", "Amazon Studios")),
        Service("Disney+", "disney_plus", 337, listOf(2739), emptyList()),
        Service("HBO Max", "hbo_max", 1899, listOf(49, 3186), listOf("HBO Films")),
        Service("Apple TV+", "apple_tv_plus", 350, listOf(2552), listOf("Apple Studios", "Apple Original Films")),
        Service("Paramount+", "paramount_plus", 531, listOf(4330), emptyList()),
        Service("Hulu", "hulu", 15, listOf(453), listOf("Hulu Originals")),
        Service("Peacock", "peacock", 386, listOf(3353), emptyList()),
        Service("Shudder", "shudder", 99, emptyList(), emptyList()),
        Service("Crunchyroll", "crunchyroll", 283, emptyList(), emptyList()),
        Service("MGM+", "mgm_plus", 34, emptyList(), emptyList()),
        Service("Discovery+", "discovery_plus", 520, emptyList(), emptyList())
    )

    /**
     * Each service. Movies: Top 10 (Netflix: Netflix's own weekly Top 10; the others: TMDB's most
     * popular this week), the service's own films, kids' Top 10, latest, top rated. Shows: Top 10,
     * kids' Top 10, latest, top rated and its originals.
     */
    private suspend fun servicesCollection(): Collection {
        val folders = services.map { svc ->
            val movieF = TmdbCollectionFilters(withWatchProviders = svc.providerId.toString(), watchRegion = "US")
            val showF = if (svc.networkIds.isNotEmpty()) TmdbCollectionFilters(withNetworks = svc.networkIds.joinToString("|")) else movieF
            val chart = if (svc.art == "netflix") "netflix" else null
            val own = svc.studios.takeIf { it.isNotEmpty() }?.let { company(*it.toTypedArray()) }
            // The service's own films; none when TMDB has no studio of that name (a "popular" row
            // would repeat the Top 10).
            val ownMovies = own?.let {
                discover(t("${svc.name} original movies", "סרטי מקור של ${svc.name}"), m, TmdbCollectionFilters(withCompanies = it), TmdbCollectionSort.VOTE_COUNT_DESC)
            }
            card("streaming_services.${svc.art}", "svc_${svc.providerId}", svc.name, listOfNotNull(
                discover(s(R.string.nachos_row_top10_movies), m, movieF).copy(top = chart, limit = 10, ranked = true),
                ownMovies,
                discover(s(R.string.nachos_row_kids_top10_movies), m, movieF.copy(withGenres = "10751")).copy(limit = 10, ranked = true),
                discover(s(R.string.nachos_row_latest_movies), m, movieF.copy(releaseDateLte = today, voteCountGte = 10), TmdbCollectionSort.RELEASE_DATE_DESC),
                discover(s(R.string.nachos_row_toprated_movies), m, movieF.copy(voteCountGte = 300), TmdbCollectionSort.VOTE_AVERAGE_DESC),
                discover(s(R.string.nachos_row_top10_shows), tv, showF).copy(top = chart, limit = 10, ranked = true),
                discover(s(R.string.nachos_row_kids_top10_shows), tv, showF.copy(withGenres = "10762|16")).copy(limit = 10, ranked = true),
                discover(s(R.string.nachos_row_latest_shows), tv, showF.copy(releaseDateLte = today), TmdbCollectionSort.FIRST_AIR_DATE_DESC),
                discover(s(R.string.nachos_row_toprated_shows), tv, showF.copy(voteCountGte = 150), TmdbCollectionSort.VOTE_AVERAGE_DESC),
                // Its originals, most watched of all time first (the Top 10 is this week's).
                discover(s(R.string.nachos_row_originals), tv, showF, TmdbCollectionSort.VOTE_COUNT_DESC)
            ))
        }
        return collection("services", R.string.nachos_collection_services, folders)
    }

    /** Studios by their TMDB company ids. */
    private suspend fun studiosCollection(): Collection {
        data class Studio(val art: String, val name: String, val companies: String, val shows: Boolean = true)
        val studios = listOf(
            Studio("marvel", "Marvel", "420"),
            Studio("dc", "DC", "9993|128064|184898"),
            Studio("a24", "A24", "41077"),
            Studio("pixar", "Pixar", "3"),
            Studio("disney_animated", t("Disney Animation", "אנימציה של דיסני"), "6125", shows = false),
            Studio("ghibli", t("Studio Ghibli", "סטודיו ג׳יבלי"), "10342", shows = false),
            Studio("lucasfilm", "Lucasfilm", "1"),
            Studio("warner_bros", "Warner Bros.", "174"),
            Studio("blumhouse", "Blumhouse", "3172"),
            Studio("universal", "Universal", "33"),
            Studio("sony", "Sony Pictures", "34|5"),
            Studio("paramount", "Paramount", "4")
        )
        val mcu = mdbRow(t("Marvel Cinematic Universe", "היקום הקולנועי של מארוול"), "movie", "marvel cinematic universe", listOf("marvel cinematic universe"))
        val folders = studios.map { st ->
            val f = TmdbCollectionFilters(withCompanies = st.companies)
            val extra = if (st.art == "marvel") listOfNotNull(mcu) else emptyList()
            card("studios.${st.art}", "studio_${st.art}", st.name, extra + standardRows(f, if (st.shows) f else null))
        }
        return collection("studios", R.string.nachos_collection_studios, folders)
    }

    /** Genres by TMDB genre ids (or language / keywords where TMDB has no such genre). */
    private suspend fun genresCollection(): Collection {
        data class G(val art: String, val title: String, val movie: TmdbCollectionFilters?, val show: TmdbCollectionFilters?)
        fun g(id: String) = TmdbCollectionFilters(withGenres = id, voteCountGte = 50)
        fun gs(id: String) = TmdbCollectionFilters(withGenres = id, voteCountGte = 20)
        val sport = keyword("sport")
        val spy = keyword("spy")
        val list = listOf(
            G("action", s(R.string.nachos_genre_action), g("28"), gs("10759")),
            G("comedy", s(R.string.nachos_genre_comedy), g("35"), gs("35")),
            G("drama", s(R.string.nachos_genre_drama), g("18"), gs("18")),
            G("sci_fi", s(R.string.nachos_genre_scifi), g("878"), gs("10765")),
            G("horror", s(R.string.nachos_genre_horror), g("27"), null),
            G("crime", s(R.string.nachos_genre_crime), g("80"), gs("80")),
            G("fantasy", s(R.string.nachos_genre_fantasy), g("14"), gs("10765")),
            G("mystery", s(R.string.nachos_genre_mystery), g("9648"), gs("9648")),
            G("romance", s(R.string.nachos_genre_romance), g("10749"), null),
            G("thrillers", s(R.string.nachos_genre_thriller), g("53"), null),
            G("documentaries", s(R.string.nachos_genre_documentary), g("99"), gs("99")),
            G("animated", s(R.string.nachos_genre_animation), g("16"), gs("16")),
            G("bollywood", t("Bollywood", "בוליווד"), TmdbCollectionFilters(withOriginalLanguage = "hi", voteCountGte = 30), TmdbCollectionFilters(withOriginalLanguage = "hi")),
            G("westerns", t("Westerns", "מערבונים"), g("37"), gs("37")),
            G("sports", t("Sports", "ספורט"), sport?.let { TmdbCollectionFilters(withKeywords = it) }, sport?.let { TmdbCollectionFilters(withKeywords = it) }),
            G("musicals", t("Musicals", "מחזות זמר"), g("10402"), null),
            G("k_drama", t("K-Drama", "דרמה קוריאנית"), null, TmdbCollectionFilters(withGenres = "18", withOriginalLanguage = "ko")),
            G("anime", t("Anime", "אנימה"), TmdbCollectionFilters(withGenres = "16", withOriginalLanguage = "ja", voteCountGte = 30), TmdbCollectionFilters(withGenres = "16", withOriginalLanguage = "ja")),
            G("spy", t("Spy thrillers", "ריגול"), spy?.let { TmdbCollectionFilters(withKeywords = it) }, spy?.let { TmdbCollectionFilters(withKeywords = it) }),
            G("war", s(R.string.nachos_genre_war), g("10752"), gs("10768")),
            G("adventure", s(R.string.nachos_genre_adventure), g("12"), gs("10759")),
            G("family", s(R.string.nachos_genre_family), g("10751"), gs("10751")),
            G("history", s(R.string.nachos_genre_history), g("36"), null),
            G("romantic_comedy", t("Romantic comedy", "קומדיה רומנטית"), TmdbCollectionFilters(withGenres = "10749,35", voteCountGte = 50), null)
        )
        return collection("genres", R.string.nachos_collection_genres, list.map { x ->
            card("genres.${x.art}", "genre_${x.art}", x.title, standardRows(x.movie, x.show))
        })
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

    /** Themes: TMDB keywords found by name (curated MDBList lists for the two TMDB can't tell). */
    private suspend fun themesCollection(): Collection {
        data class Theme(val art: String, val title: String, val keyword: String?, val shows: Boolean = true, val list: Pair<String, List<String>>? = null)
        val themes = listOf(
            Theme("themed_curated.mindfuck_movies", t("Mind-bending", "מסובבי מוח"), "psychological thriller", false, "mindfuck movies" to listOf("mindf")),
            Theme("themed_curated.plot_twists", t("Plot twists", "טוויסטים בעלילה"), "plot twist", false, "plot twist movies" to listOf("twist")),
            Theme("themed_curated.heist_movies", t("Heist", "שוד"), "heist"),
            Theme("themed_curated.time_travel", t("Time travel", "מסע בזמן"), "time travel"),
            Theme("themed_curated.superhero", t("Superheroes", "גיבורי על"), "superhero"),
            Theme("themed_curated.zombies", t("Zombies", "זומבים"), "zombie"),
            Theme("moods_themes.apocalypse", t("Apocalypse", "אפוקליפסה"), "post-apocalyptic future"),
            Theme("themed_curated.serial_killer", t("Serial killers", "רוצחים סדרתיים"), "serial killer"),
            Theme("moods_themes.whodunnit", t("Whodunit", "מי עשה את זה"), "whodunit"),
            Theme("themed_curated.time_loop", t("Time loop", "לולאת זמן"), "time loop", shows = false),
            Theme("themed_curated.outer_space", t("Outer space", "החלל"), "outer space"),
            Theme("themed_curated.true_crime", t("True crime", "פשע אמיתי"), "true crime")
        )
        val folders = themes.map { th ->
            val listRow = th.list?.let { (q, words) -> mdbRow(th.title, "movie", q, words) }
            val k = th.keyword?.let { keyword(it) }
            val rows = listOfNotNull(listRow) + (k?.let { kw ->
                val f = TmdbCollectionFilters(withKeywords = kw)
                standardRows(f, if (th.shows) f else null, latest = false)
            } ?: emptyList())
            card(th.art, "theme_${th.art.substringAfter('.')}", th.title, rows)
        } + listOf(
            card("themed_curated.modern_horror", "theme_modern_horror", t("Modern horror", "אימה מודרנית"), listOf(
                discover(movies, m, TmdbCollectionFilters(withGenres = "27", releaseDateGte = "2010-01-01", voteCountGte = 500)),
                discover(s(R.string.nachos_row_toprated_movies), m, TmdbCollectionFilters(withGenres = "27", releaseDateGte = "2010-01-01", voteCountGte = 500), TmdbCollectionSort.VOTE_AVERAGE_DESC)
            )),
            card("themed_curated.horror_classics", "theme_horror_classics", t("Horror classics", "קלאסיקות אימה"), listOf(
                discover(movies, m, TmdbCollectionFilters(withGenres = "27", releaseDateLte = "1989-12-31", voteCountGte = 300), TmdbCollectionSort.VOTE_COUNT_DESC),
                discover(s(R.string.nachos_row_toprated_movies), m, TmdbCollectionFilters(withGenres = "27", releaseDateLte = "1989-12-31", voteCountGte = 300), TmdbCollectionSort.VOTE_AVERAGE_DESC)
            ))
        )
        return collection("themes", R.string.nachos_collection_themes, folders)
    }

    /** Decades: popular and top rated of each, movies and shows. */
    private fun decadesCollection(): Collection {
        val folders = listOf(2020, 2010, 2000, 1990, 1980, 1970, 1960).map { start ->
            val f = TmdbCollectionFilters(releaseDateGte = "$start-01-01", releaseDateLte = "${start + 9}-12-31", voteCountGte = 100)
            card("by_decade.${start}s", "decade_$start", text.getString(R.string.nachos_decade, start), listOf(
                discover(movies, m, f, TmdbCollectionSort.VOTE_COUNT_DESC),
                discover(s(R.string.nachos_row_toprated_movies), m, f.copy(voteCountGte = 300), TmdbCollectionSort.VOTE_AVERAGE_DESC),
                discover(shows, tv, f.copy(voteCountGte = 50), TmdbCollectionSort.VOTE_COUNT_DESC),
                discover(s(R.string.nachos_row_toprated_shows), tv, f.copy(voteCountGte = 100), TmdbCollectionSort.VOTE_AVERAGE_DESC)
            ))
        } + card("by_decade.1950s_and_before", "decade_1950", t("1950s & before", "שנות ה־50 ולפני"), listOf(
            discover(movies, m, TmdbCollectionFilters(releaseDateLte = "1959-12-31", voteCountGte = 100), TmdbCollectionSort.VOTE_COUNT_DESC),
            discover(s(R.string.nachos_row_toprated_movies), m, TmdbCollectionFilters(releaseDateLte = "1959-12-31", voteCountGte = 300), TmdbCollectionSort.VOTE_AVERAGE_DESC)
        ))
        return collection("decades", R.string.nachos_collection_decades, folders)
    }

    /**
     * Awards. With the owner's MDBList key: the winners of each category from public lists (each
     * list is narrowed to the server as a whole). Otherwise TMDB keywords whose names match the award.
     */
    private suspend fun awardsCollection(): Collection {
        data class Award(val art: String, val title: String, val queries: List<String>, val mustHave: List<String>, val shows: Boolean)
        val awards = listOf(
            Award("academy", s(R.string.nachos_award_oscar), listOf("oscar", "academy award"), listOf("oscar", "academy award"), false),
            Award("golden_globes", s(R.string.nachos_award_globe), listOf("golden globe"), listOf("golden globe"), true),
            Award("cannes", s(R.string.nachos_award_cannes), listOf("palme d'or", "cannes"), listOf("palme", "cannes"), false),
            Award("bafta", "BAFTA", listOf("bafta"), listOf("bafta"), false),
            Award("emmy", s(R.string.nachos_award_emmy), listOf("emmy"), listOf("emmy"), true),
            Award("venice", t("Venice Film Festival", "פסטיבל ונציה"), listOf("golden lion", "venice film festival"), listOf("golden lion", "venice"), false),
            Award("berlin", t("Berlinale", "פסטיבל ברלין"), listOf("golden bear", "berlin international film festival"), listOf("golden bear", "berlin"), false),
            Award("sundance", t("Sundance", "סאנדנס"), listOf("sundance"), listOf("sundance"), false)
        )
        val lists: Map<String, List<TmdbCollectionSource>> = if (!NachosMdbList.enabled) emptyMap() else mapOf(
            "academy" to listOfNotNull(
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
            "golden_globes" to listOfNotNull(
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
        val folders = awards.map { a ->
            // First row: every category's titles together (each list alone may have only a few
            // titles on the server).
            val rows = lists[a.art]?.takeIf { it.isNotEmpty() }?.let { found ->
                val all = if (found.size < 2) emptyList() else listOf(found.first().copy(
                    title = t("All ${a.title} titles", "כל הזוכים והמועמדים – ${a.title}"),
                    mdbMore = found.drop(1).mapNotNull { it.mdbList }.joinToString(",")
                ))
                all + found
            } ?: run {
                val ids = a.queries.flatMap { q -> runCatching { resolver.searchKeywords(q) }.getOrDefault(emptyMap()).entries }
                    .filter { (_, name) -> a.mustHave.any { name.contains(it, ignoreCase = true) } }
                    .map { it.key }.distinct().take(6)
                if (ids.isEmpty()) emptyList()
                else TmdbCollectionFilters(withKeywords = ids.joinToString("|")).let { f -> standardRows(f, if (a.shows) f else null, latest = false) }
            }
            card("awards.${a.art}", "award_${a.art}", a.title, rows)
        }
        return collection("awards", R.string.nachos_collection_awards, folders)
    }

    companion object {
        private const val TAG = "NachosCollections"
        const val ID_PREFIX = "nachos-"
        /** The owner's collections (from the dashboard). */
        const val OWNER_PREFIX = "${ID_PREFIX}o-"
        private const val KEY_OWNER_VERSION = "owner_version"
        private const val BUILT_IN_TOKEN = "builtin:v9"
    }
}
