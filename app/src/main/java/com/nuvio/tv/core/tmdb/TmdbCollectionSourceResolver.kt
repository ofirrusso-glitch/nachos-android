package com.nuvio.tv.core.tmdb

import android.content.Context
import com.nuvio.tv.BuildConfig
import com.nuvio.tv.R
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.data.local.TmdbSettingsDataStore
import com.nuvio.tv.data.remote.api.TmdbApi
import com.nuvio.tv.data.remote.api.TmdbCollectionSearchResult
import com.nuvio.tv.data.remote.api.TmdbCompanySearchResult
import com.nuvio.tv.data.remote.api.TmdbDiscoverResult
import com.nuvio.tv.data.remote.api.TmdbListItem
import com.nuvio.tv.data.remote.api.TmdbPersonCreditCast
import com.nuvio.tv.data.remote.api.TmdbPersonCreditCrew
import com.nuvio.tv.domain.model.CatalogRow
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.model.TmdbCollectionMediaType
import com.nuvio.tv.domain.model.TmdbCollectionSort
import com.nuvio.tv.domain.model.TmdbCollectionSource
import com.nuvio.tv.domain.model.TmdbCollectionSourceType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import dagger.hilt.android.qualifiers.ApplicationContext

data class TmdbSourceImportMetadata(
    val title: String? = null,
    val coverImageUrl: String? = null
)

private const val MIN_ROW_ITEMS = 14
private const val MAX_FILL_PAGES = 24
private const val ROW_CACHE_MS = 20 * 60 * 1000L
private const val ROW_CACHE_MAX = 300

@Singleton
class TmdbCollectionSourceResolver @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val tmdbApi: TmdbApi,
    private val tmdbSettingsDataStore: TmdbSettingsDataStore,
    private val nachosAvailability: dagger.Lazy<com.nuvio.tv.nachos.NachosAvailability>? = null,
    private val nachosCards: dagger.Lazy<com.nuvio.tv.nachos.NachosTitleCards>? = null
) {
    private fun string(resId: Int): String = appContext.getString(resId)

    /** Nachos: rows already worked out (same source, page, profile kind), kept for a while. */
    private data class CachedRow(val row: CatalogRow, val at: Long)
    private val rowCache = java.util.concurrent.ConcurrentHashMap<String, CachedRow>()

    private fun kidsActive(): Boolean = runCatching {
        dagger.hilt.android.EntryPointAccessors.fromApplication(appContext, com.nuvio.tv.nachos.NachosKidsEntryPoint::class.java)
            .nachosKids().active.value
    }.getOrDefault(false)

    fun resolve(source: TmdbCollectionSource, page: Int = 1): Flow<NetworkResult<CatalogRow>> = flow {
        val cacheKey = "$source|$page|${kidsActive()}|${com.nuvio.tv.nachos.NachosKeys.allCollectionTitles}"
        rowCache[cacheKey]?.takeIf { System.currentTimeMillis() - it.at < ROW_CACHE_MS }?.let {
            emit(NetworkResult.Success(it.row))
            return@flow
        }
        emit(NetworkResult.Loading)
        // Nachos: a list of numbers shows its first titles at once and the rest as it comes.
        val cards = nachosCards?.get()
        if (cards != null && source.picked != null) {
            if (page > 1) { emit(NetworkResult.Success(row(source, page, false, emptyList()))); return@flow }
            pickedRow(cards, source).collect { (row, whole) ->
                if (whole) {
                    if (rowCache.size > ROW_CACHE_MAX) rowCache.clear()
                    rowCache[cacheKey] = CachedRow(row, System.currentTimeMillis())
                }
                emit(NetworkResult.Success(row))
            }
            return@flow
        }
        val result = runCatching {
            withContext(Dispatchers.IO) {
                // Nachos: rows show only what's on the media server, so a page can come back with a
                // few titles. Following pages are read (up to MAX_FILL_PAGES more) until the row is
                // full enough; the row then says the last page it used, for "load more".
                var row = narrowedPage(source, page)
                var last = page
                val wanted = source.limit ?: MIN_ROW_ITEMS
                // Two following pages at a time, then five, so a small library's rows fill quickly too.
                while (row.items.size < wanted && row.hasMore && last - page < MAX_FILL_PAGES) {
                    val pages = (last + 1..minOf(last + (if (last == page) 2 else 5), page + MAX_FILL_PAGES)).toList()
                    val nextRows = kotlinx.coroutines.coroutineScope {
                        pages.map { p -> async { runCatching { narrowedPage(source, p) }.getOrNull() } }.map { it.await() }
                    }
                    for (next in nextRows) {
                        last++
                        if (next == null) { row = row.copy(hasMore = false); break }
                        val ids = row.items.mapTo(HashSet()) { it.id }
                        row = row.copy(items = row.items + next.items.filter { it.id !in ids }, hasMore = next.hasMore)
                        if (!next.hasMore) break
                    }
                }
                row = row.copy(currentPage = last)
                // A "Top 10": the first ten that are on the server, nothing more to load.
                source.limit?.let { n -> row.copy(items = row.items.take(n), hasMore = false, supportsSkip = false) } ?: row
            }
        }
        result.fold(
            onSuccess = {
                if (rowCache.size > ROW_CACHE_MAX) rowCache.clear()
                rowCache[cacheKey] = CachedRow(it, System.currentTimeMillis())
                emit(NetworkResult.Success(it))
            },
            onFailure = {
                if (it is kotlinx.coroutines.CancellationException) throw it
                emit(NetworkResult.Error(it.message ?: string(R.string.tmdb_error_load_source)))
            }
        )
    }

    /**
     * Nachos: the titles of a list in its order, first the ones that are known. Which of them are on the
     * media server is found out meanwhile: the others are marked, or left out when the owner wants that.
     * The second value says that nothing more is coming.
     */
    private fun pickedRow(cards: com.nuvio.tv.nachos.NachosTitleCards, source: TmdbCollectionSource): Flow<Pair<CatalogRow, Boolean>> = channelFlow {
        val language = tmdbSettingsDataStore.settings.first().language
        val kind = if (source.mediaType == TmdbCollectionMediaType.TV) "series" else "movie"
        val all = com.nuvio.tv.nachos.NachosKeys.allCollectionTitles
        val kids = runCatching {
            dagger.hilt.android.EntryPointAccessors.fromApplication(appContext, com.nuvio.tv.nachos.NachosKidsEntryPoint::class.java).nachosKids()
        }.getOrNull()?.takeIf { it.active.value }
        val titles = source.picked.orEmpty().distinct().map { "$kind:tmdb:$it" }
            // A Top 10 of the whole list needs only its first ten (a few more, for ones TMDB took away).
            .let { list -> source.limit?.takeIf { all && kids == null }?.let { n -> list.take(n + 5) } ?: list }
        val available = nachosAvailability?.get()
        suspend fun made(items: List<MetaPreview>): CatalogRow {
            val shown = kids?.filterForKids(items) ?: items
            return row(source, 1, false, source.limit?.let(shown::take) ?: shown)
        }
        var last: List<MetaPreview> = emptyList()
        cards.inParts(titles, language).collect { known ->
            last = titles.mapNotNull(known::get)
            // (With "only what is on the server", what isn't checked yet isn't shown yet.)
            if (all) send(made(last) to false)
            else if (available != null) send(made(available.filterItems(last)) to false)
        }
        if (!all || available == null || !available.hasServer()) { send(made(if (all || available == null) last else available.filterItems(last)) to true); return@channelFlow }
        val there = available.known(last)
        send(made(last.mapIndexed { i, item -> if (there[i] == false) item.copy(onServer = false) else item }) to there.none { it == null })
    }.flowOn(Dispatchers.IO)

    /** One page of the source, with Netflix's chart first (page 1) and narrowed to the server. */
    private suspend fun narrowedPage(source: TmdbCollectionSource, page: Int): CatalogRow {
        val language = tmdbSettingsDataStore.settings.first().language
        var row = if (source.picked != null) resolvePicked(source, language, page)
        else if (source.mdbList != null) resolveMdbList(source, page) else when (source.sourceType) {
            TmdbCollectionSourceType.LIST -> resolveList(source, language, page)
            TmdbCollectionSourceType.COLLECTION -> resolveCollection(source, language)
            TmdbCollectionSourceType.PERSON,
            TmdbCollectionSourceType.DIRECTOR -> resolvePersonCredits(source, language)
            TmdbCollectionSourceType.COMPANY,
            TmdbCollectionSourceType.NETWORK,
            TmdbCollectionSourceType.DISCOVER -> resolveDiscover(source, language, page)
        }
        // Nachos: Netflix's official weekly Top 10 first (page 1), then the rest without repeats.
        if (page == 1 && source.top == "netflix") {
            row = runCatching {
                val chart = com.nuvio.tv.nachos.NachosTop10.netflix(source.mediaType == TmdbCollectionMediaType.TV, language)
                val ids = chart.mapTo(HashSet()) { it.id }
                row.copy(items = chart + row.items.filter { it.id !in ids })
            }.getOrDefault(row)
        }
        // Nachos: collection cards show only what's on the media server, so everything plays,
        // and on a kids profile only titles rated for children.
        val onServer = try {
            nachosAvailability?.get()?.filterToServer(row) ?: row
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            row
        }
        val kids = runCatching {
            dagger.hilt.android.EntryPointAccessors.fromApplication(appContext, com.nuvio.tv.nachos.NachosKidsEntryPoint::class.java).nachosKids()
        }.getOrNull()
        return if (kids != null && kids.active.value) onServer.copy(items = kids.filterForKids(onServer.items)) else onServer
    }

    /** Nachos: titles picked by hand in the dashboard, in their order, all at once. */
    private suspend fun resolvePicked(source: TmdbCollectionSource, language: String, page: Int): CatalogRow {
        val series = source.mediaType == TmdbCollectionMediaType.TV
        val titles = if (page > 1) emptyList()
            else com.nuvio.tv.nachos.nachosPickedTitles(source.picked.orEmpty().map { series to it }, language)
        return row(source = source, page = page, hasMore = false, items = titles)
    }

    /**
     * Nachos: a public MDBList list in its own order, all at once (up to 300), so narrowing it to
     * the server keeps every title that's there instead of a few per page.
     */
    private suspend fun resolveMdbList(source: TmdbCollectionSource, page: Int): CatalogRow {
        val kind = if (source.mediaType == TmdbCollectionMediaType.TV) "show" else "movie"
        val ids = listOfNotNull(source.mdbList) + source.mdbMore.orEmpty().split(',').mapNotNull { it.trim().toLongOrNull() }
        val all = if (page > 1) emptyList() else ids.distinct().flatMap { id ->
            com.nuvio.tv.nachos.NachosMdbList.items(appContext, id, kind)
        }.distinctBy { it.id }
        return row(source = source, page = page, hasMore = false, items = all.take(500))
    }

    suspend fun searchCompanies(query: String): List<TmdbCompanySearchResult> = withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext emptyList()
        tmdbApi.searchCompanies(com.nuvio.tv.nachos.NachosKeys.tmdb, query.trim()).body()?.results.orEmpty()
    }

    suspend fun searchCollections(query: String): List<TmdbCollectionSearchResult> = withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext emptyList()
        val language = tmdbSettingsDataStore.settings.first().language
        tmdbApi.searchCollections(com.nuvio.tv.nachos.NachosKeys.tmdb, query.trim(), language).body()?.results.orEmpty()
    }

    suspend fun listImportMetadata(id: Int): TmdbSourceImportMetadata = withContext(Dispatchers.IO) {
        val language = tmdbSettingsDataStore.settings.first().language
        val body = tmdbApi.getListDetails(id, com.nuvio.tv.nachos.NachosKeys.tmdb, language, 1).body()
            ?: error(string(R.string.tmdb_error_list_not_found))
        TmdbSourceImportMetadata(
            title = body.name?.takeIf { it.isNotBlank() }
        )
    }

    suspend fun collectionImportMetadata(id: Int): TmdbSourceImportMetadata = withContext(Dispatchers.IO) {
        val language = tmdbSettingsDataStore.settings.first().language
        val body = tmdbApi.getCollectionDetails(id, com.nuvio.tv.nachos.NachosKeys.tmdb, language).body()
            ?: error(string(R.string.tmdb_error_collection_not_found))
        TmdbSourceImportMetadata(
            title = body.name?.takeIf { it.isNotBlank() },
            coverImageUrl = imageUrl(body.posterPath, "w500") ?: imageUrl(body.backdropPath, "w1280")
        )
    }

    suspend fun companyImportMetadata(id: Int): TmdbSourceImportMetadata = withContext(Dispatchers.IO) {
        val body = tmdbApi.getCompanyDetails(id, com.nuvio.tv.nachos.NachosKeys.tmdb).body()
            ?: error(string(R.string.tmdb_error_company_not_found))
        TmdbSourceImportMetadata(
            title = body.name?.takeIf { it.isNotBlank() },
            coverImageUrl = imageUrl(body.logoPath, "w500")
        )
    }

    suspend fun networkImportMetadata(id: Int): TmdbSourceImportMetadata = withContext(Dispatchers.IO) {
        val body = tmdbApi.getNetworkDetails(id, com.nuvio.tv.nachos.NachosKeys.tmdb).body()
            ?: error(string(R.string.tmdb_error_network_not_found))
        TmdbSourceImportMetadata(
            title = body.name?.takeIf { it.isNotBlank() },
            coverImageUrl = imageUrl(body.logoPath, "w500")
        )
    }

    suspend fun personImportMetadata(id: Int): TmdbSourceImportMetadata = withContext(Dispatchers.IO) {
        val language = tmdbSettingsDataStore.settings.first().language
        val body = tmdbApi.getPersonDetails(id, com.nuvio.tv.nachos.NachosKeys.tmdb, language).body()
            ?: error(string(R.string.tmdb_error_person_not_found))
        TmdbSourceImportMetadata(
            title = body.name?.takeIf { it.isNotBlank() },
            coverImageUrl = imageUrl(body.profilePath, "w500")
        )
    }

    suspend fun searchKeywords(query: String): Map<Int, String> = withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext emptyMap()
        tmdbApi.searchKeywords(com.nuvio.tv.nachos.NachosKeys.tmdb, query.trim()).body()?.results.orEmpty()
            .mapNotNull { result ->
                val name = result.name?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                result.id to name
            }
            .toMap()
    }

    suspend fun genres(mediaType: TmdbCollectionMediaType): Map<Int, String> = withContext(Dispatchers.IO) {
        val language = tmdbSettingsDataStore.settings.first().language
        val response = when (mediaType) {
            TmdbCollectionMediaType.MOVIE -> tmdbApi.getMovieGenres(com.nuvio.tv.nachos.NachosKeys.tmdb, language)
            TmdbCollectionMediaType.TV -> tmdbApi.getTvGenres(com.nuvio.tv.nachos.NachosKeys.tmdb, language)
        }
        response.body()?.genres.orEmpty().associate { it.id to it.name }
    }

    fun parseTmdbId(input: String): Int? {
        val trimmed = input.trim()
        trimmed.toIntOrNull()?.let { return it }
        return Regex("""(?:list|collection|company|network|person)/(\d+)""")
            .find(trimmed)
            ?.groupValues
            ?.getOrNull(1)
            ?.toIntOrNull()
            ?: Regex("""[?&]id=(\d+)""")
                .find(trimmed)
                ?.groupValues
                ?.getOrNull(1)
                ?.toIntOrNull()
    }

    private suspend fun resolveList(source: TmdbCollectionSource, language: String, page: Int): CatalogRow {
        val id = source.tmdbId ?: error(string(R.string.tmdb_error_missing_list_id))
        val body = tmdbApi.getListDetails(id, com.nuvio.tv.nachos.NachosKeys.tmdb, language, page).body()
            ?: error(string(R.string.tmdb_error_list_not_found))
        val items = body.items.orEmpty()
            .mapNotNull { it.toPreview() }
            .sortedFor(source.sortBy)
            .distinctBy { "${it.apiType}:${it.id}" }
        return row(
            source = source.copy(title = source.title.ifBlank { body.name ?: string(R.string.collections_editor_tmdb_default_list) }),
            page = body.page ?: page,
            hasMore = (body.page ?: page) < (body.totalPages ?: page),
            items = items
        )
    }

    private suspend fun resolveCollection(source: TmdbCollectionSource, language: String): CatalogRow {
        val id = source.tmdbId ?: error(string(R.string.tmdb_error_missing_collection_id))
        val body = tmdbApi.getCollectionDetails(id, com.nuvio.tv.nachos.NachosKeys.tmdb, language).body()
            ?: error(string(R.string.tmdb_error_collection_not_found))
        val items = body.parts.orEmpty()
            .mapNotNull {
                val title = it.title?.takeIf { value -> value.isNotBlank() } ?: return@mapNotNull null
                MetaPreview(
                    id = "tmdb:${it.id}",
                    type = ContentType.MOVIE,
                    rawType = "movie",
                    name = title,
                    poster = imageUrl(it.posterPath, "w500") ?: imageUrl(it.backdropPath, "w780"),
                    posterShape = PosterShape.POSTER,
                    background = imageUrl(it.backdropPath, "w1280"),
                    logo = null,
                    description = it.overview?.takeIf { value -> value.isNotBlank() },
                    releaseInfo = it.releaseDate?.take(4),
                    released = it.releaseDate?.takeIf { value -> value.isNotBlank() },
                    imdbRating = it.voteAverage?.toFloat(),
                    voteCount = it.voteCount,
                    genres = emptyList()
                )
            }
            .sortedFor(source.sortBy)
        return row(
            source = source.copy(title = source.title.ifBlank { body.name ?: string(R.string.collections_editor_tmdb_collection) }),
            page = 1,
            hasMore = false,
            items = items
        )
    }

    private suspend fun resolvePersonCredits(source: TmdbCollectionSource, language: String): CatalogRow {
        val id = source.tmdbId ?: error(string(R.string.tmdb_error_missing_person_id))
        val body = tmdbApi.getPersonCombinedCredits(id, com.nuvio.tv.nachos.NachosKeys.tmdb, language).body()
            ?: error(string(R.string.tmdb_error_person_credits_not_found))
        val items = when (source.sourceType) {
            TmdbCollectionSourceType.DIRECTOR -> body.crew.orEmpty()
                .filter { it.job.equals("Director", ignoreCase = true) }
                .mapNotNull { it.toPreview(source.mediaType) }
            else -> body.cast.orEmpty().mapNotNull { it.toPreview(source.mediaType) }
        }
            .distinctBy { "${it.apiType}:${it.id}" }
            .sortedFor(source.sortBy)
        return row(
            source = source,
            page = 1,
            hasMore = false,
            items = items
        )
    }

    private suspend fun resolveDiscover(source: TmdbCollectionSource, language: String, page: Int): CatalogRow {
        val mediaType = if (source.sourceType == TmdbCollectionSourceType.NETWORK) {
            TmdbCollectionMediaType.TV
        } else {
            source.mediaType
        }
        val filters = source.filters
        val today = LocalDate.now().toString()
        val response = when (mediaType) {
            TmdbCollectionMediaType.MOVIE -> tmdbApi.discoverMovies(
                apiKey = com.nuvio.tv.nachos.NachosKeys.tmdb,
                language = language,
                page = page,
                sortBy = movieSort(source.sortBy),
                withCompanies = when (source.sourceType) {
                    TmdbCollectionSourceType.COMPANY -> source.tmdbId?.toString()
                    else -> filters.withCompanies
                },
                releaseDateLte = filters.releaseDateLte,
                voteCountGte = filters.voteCountGte,
                withGenres = filters.withGenres,
                releaseDateGte = filters.releaseDateGte,
                voteAverageGte = filters.voteAverageGte,
                voteAverageLte = filters.voteAverageLte,
                withOriginalLanguage = filters.withOriginalLanguage,
                withOriginCountry = filters.withOriginCountry,
                withKeywords = filters.withKeywords,
                withoutKeywords = filters.withoutKeywords,
                year = filters.year,
                watchRegion = if (!filters.withWatchProviders.isNullOrBlank() || !filters.withoutWatchProviders.isNullOrBlank()) {
                    filters.watchRegion?.takeIf { it.isNotBlank() } ?: "US"
                } else null,
                withWatchProviders = filters.withWatchProviders,
                withWatchMonetizationTypes = if (!filters.withWatchProviders.isNullOrBlank()) "flatrate|free|ads|rent|buy" else null,
                withoutCompanies = filters.withoutCompanies,
                withoutGenres = filters.withoutGenres,
                withoutWatchProviders = filters.withoutWatchProviders
            ).body()
            TmdbCollectionMediaType.TV -> tmdbApi.discoverTv(
                apiKey = com.nuvio.tv.nachos.NachosKeys.tmdb,
                language = language,
                page = page,
                sortBy = tvSort(source.sortBy),
                withCompanies = when (source.sourceType) {
                    TmdbCollectionSourceType.COMPANY -> source.tmdbId?.toString()
                    else -> filters.withCompanies
                },
                withNetworks = when (source.sourceType) {
                    TmdbCollectionSourceType.NETWORK -> source.tmdbId?.toString()
                    else -> filters.withNetworks
                },
                firstAirDateLte = filters.releaseDateLte ?: if (source.sourceType == TmdbCollectionSourceType.NETWORK) today else null,
                withStatus = if (source.sourceType == TmdbCollectionSourceType.NETWORK) "0|3|4" else null,
                voteCountGte = filters.voteCountGte,
                withGenres = filters.withGenres,
                firstAirDateGte = filters.releaseDateGte,
                voteAverageGte = filters.voteAverageGte,
                voteAverageLte = filters.voteAverageLte,
                withOriginalLanguage = filters.withOriginalLanguage,
                withOriginCountry = filters.withOriginCountry,
                withKeywords = filters.withKeywords,
                withoutKeywords = filters.withoutKeywords,
                firstAirDateYear = filters.year,
                watchRegion = if (!filters.withWatchProviders.isNullOrBlank() || !filters.withoutWatchProviders.isNullOrBlank()) {
                    filters.watchRegion?.takeIf { it.isNotBlank() } ?: "US"
                } else null,
                withWatchProviders = filters.withWatchProviders,
                withWatchMonetizationTypes = if (!filters.withWatchProviders.isNullOrBlank()) "flatrate|free|ads|rent|buy" else null,
                withoutCompanies = filters.withoutCompanies,
                withoutGenres = filters.withoutGenres,
                withoutWatchProviders = filters.withoutWatchProviders
            ).body()
        } ?: error(string(R.string.tmdb_error_discover_no_data))
        val items = response.results.orEmpty().mapNotNull { it.toPreview(mediaType) }.distinctBy { it.id }
        return row(
            source = source.copy(mediaType = mediaType),
            page = response.page ?: page,
            hasMore = (response.page ?: page) < (response.totalPages ?: page) && items.isNotEmpty(),
            items = items
        )
    }

    private fun row(source: TmdbCollectionSource, page: Int, hasMore: Boolean, items: List<MetaPreview>): CatalogRow {
        val mediaType = if (source.mediaType == TmdbCollectionMediaType.TV) "series" else source.mediaType.value
        return CatalogRow(
            addonId = "tmdb",
            addonName = "TMDB",
            addonBaseUrl = "",
            catalogId = source.key(),
            catalogName = source.title,
            type = ContentType.fromString(mediaType),
            rawType = mediaType,
            items = items,
            isLoading = false,
            hasMore = hasMore,
            currentPage = page,
            supportsSkip = hasMore,
            skipStep = 20
        )
    }

    private fun List<MetaPreview>.sortedFor(sortBy: String): List<MetaPreview> {
        return when (sortBy) {
            TmdbCollectionSort.ORIGINAL.value -> this
            TmdbCollectionSort.VOTE_AVERAGE_DESC.value -> sortedWith(
                compareByDescending<MetaPreview> { it.imdbRating ?: -1f }
                    .thenByDescending { it.releaseInfo ?: "" }
            )
            TmdbCollectionSort.VOTE_COUNT_DESC.value -> sortedWith(
                compareByDescending<MetaPreview> { it.voteCount ?: -1 }
                    .thenByDescending { it.imdbRating ?: -1f }
            )
            TmdbCollectionSort.RELEASE_DATE_DESC.value,
            TmdbCollectionSort.FIRST_AIR_DATE_DESC.value -> sortedByDescending { it.releaseInfo ?: "" }
            TmdbCollectionSort.POPULAR_DESC.value -> this
            else -> this
        }
    }

    private fun TmdbListItem.toPreview(): MetaPreview? {
        val media = mediaType?.lowercase(Locale.US)
        val contentType = when (media) {
            "tv" -> ContentType.SERIES
            else -> ContentType.MOVIE
        }
        val rawType = if (contentType == ContentType.SERIES) "series" else "movie"
        val title = title?.takeIf { it.isNotBlank() }
            ?: name?.takeIf { it.isNotBlank() }
            ?: originalTitle?.takeIf { it.isNotBlank() }
            ?: originalName?.takeIf { it.isNotBlank() }
            ?: return null
        return MetaPreview(
            id = "tmdb:$id",
            type = contentType,
            rawType = rawType,
            name = title,
            poster = imageUrl(posterPath, "w500") ?: imageUrl(backdropPath, "w780"),
            posterShape = PosterShape.POSTER,
            background = imageUrl(backdropPath, "w1280"),
            logo = null,
            description = overview?.takeIf { it.isNotBlank() },
            releaseInfo = (releaseDate ?: firstAirDate)?.take(4),
            released = (releaseDate ?: firstAirDate)?.takeIf { it.isNotBlank() },
            imdbRating = voteAverage?.toFloat(),
            voteCount = voteCount,
            genres = emptyList()
        )
    }

    private fun TmdbDiscoverResult.toPreview(mediaType: TmdbCollectionMediaType): MetaPreview? {
        val title = title?.takeIf { it.isNotBlank() }
            ?: name?.takeIf { it.isNotBlank() }
            ?: originalTitle?.takeIf { it.isNotBlank() }
            ?: originalName?.takeIf { it.isNotBlank() }
            ?: return null
        val contentType = if (mediaType == TmdbCollectionMediaType.TV) ContentType.SERIES else ContentType.MOVIE
        val rawType = if (mediaType == TmdbCollectionMediaType.TV) "series" else "movie"
        return MetaPreview(
            id = "tmdb:$id",
            type = contentType,
            rawType = rawType,
            name = title,
            poster = imageUrl(posterPath, "w500") ?: imageUrl(backdropPath, "w780"),
            posterShape = PosterShape.POSTER,
            background = imageUrl(backdropPath, "w1280"),
            logo = null,
            description = overview?.takeIf { it.isNotBlank() },
            releaseInfo = when (mediaType) {
                TmdbCollectionMediaType.MOVIE -> releaseDate?.take(4)
                TmdbCollectionMediaType.TV -> firstAirDate?.take(4)
            },
            released = when (mediaType) {
                TmdbCollectionMediaType.MOVIE -> releaseDate?.takeIf { it.isNotBlank() }
                TmdbCollectionMediaType.TV -> firstAirDate?.takeIf { it.isNotBlank() }
            },
            imdbRating = voteAverage?.toFloat(),
            voteCount = voteCount,
            genres = emptyList()
        )
    }

    private fun TmdbPersonCreditCast.toPreview(mediaType: TmdbCollectionMediaType): MetaPreview? {
        if (!matchesMediaType(mediaType, this.mediaType)) return null
        val title = title?.takeIf { it.isNotBlank() }
            ?: name?.takeIf { it.isNotBlank() }
            ?: return null
        val contentType = if (mediaType == TmdbCollectionMediaType.TV) ContentType.SERIES else ContentType.MOVIE
        val rawType = if (mediaType == TmdbCollectionMediaType.TV) "series" else "movie"
        return MetaPreview(
            id = "tmdb:$id",
            type = contentType,
            rawType = rawType,
            name = title,
            poster = imageUrl(posterPath, "w500") ?: imageUrl(backdropPath, "w780"),
            posterShape = PosterShape.POSTER,
            background = imageUrl(backdropPath, "w1280"),
            logo = null,
            description = overview?.takeIf { it.isNotBlank() },
            releaseInfo = when (mediaType) {
                TmdbCollectionMediaType.MOVIE -> releaseDate?.take(4)
                TmdbCollectionMediaType.TV -> firstAirDate?.take(4)
            },
            released = when (mediaType) {
                TmdbCollectionMediaType.MOVIE -> releaseDate?.takeIf { it.isNotBlank() }
                TmdbCollectionMediaType.TV -> firstAirDate?.takeIf { it.isNotBlank() }
            },
            imdbRating = voteAverage?.toFloat(),
            voteCount = voteCount,
            genres = emptyList()
        )
    }

    private fun TmdbPersonCreditCrew.toPreview(mediaType: TmdbCollectionMediaType): MetaPreview? {
        if (!matchesMediaType(mediaType, this.mediaType)) return null
        val title = title?.takeIf { it.isNotBlank() }
            ?: name?.takeIf { it.isNotBlank() }
            ?: return null
        val contentType = if (mediaType == TmdbCollectionMediaType.TV) ContentType.SERIES else ContentType.MOVIE
        val rawType = if (mediaType == TmdbCollectionMediaType.TV) "series" else "movie"
        return MetaPreview(
            id = "tmdb:$id",
            type = contentType,
            rawType = rawType,
            name = title,
            poster = imageUrl(posterPath, "w500") ?: imageUrl(backdropPath, "w780"),
            posterShape = PosterShape.POSTER,
            background = imageUrl(backdropPath, "w1280"),
            logo = null,
            description = overview?.takeIf { it.isNotBlank() },
            releaseInfo = when (mediaType) {
                TmdbCollectionMediaType.MOVIE -> releaseDate?.take(4)
                TmdbCollectionMediaType.TV -> firstAirDate?.take(4)
            },
            released = when (mediaType) {
                TmdbCollectionMediaType.MOVIE -> releaseDate?.takeIf { it.isNotBlank() }
                TmdbCollectionMediaType.TV -> firstAirDate?.takeIf { it.isNotBlank() }
            },
            imdbRating = voteAverage?.toFloat(),
            voteCount = voteCount,
            genres = emptyList()
        )
    }

    private fun TmdbCollectionSource.key(): String {
        return buildString {
            append("tmdb_")
            append(sourceType.name.lowercase(Locale.US))
            tmdbId?.let {
                append("_")
                append(it)
            }
            append("_")
            append(mediaType.value)
            append("_")
            append(sortBy.replace('.', '_'))
            filters.hashCode().takeIf { sourceType == TmdbCollectionSourceType.DISCOVER }?.let {
                append("_")
                append(it.toUInt().toString(16))
            }
            limit?.let { append("_top").append(it) }
            top?.let { append("_chart_").append(it) }
            mdbList?.let { append("_mdb").append(it) }
            picked?.let { append("_picked").append(it.hashCode().toUInt().toString(16)) }
            mdbMore?.let { append("_more").append(it.hashCode().toUInt().toString(16)) }
        }
    }

    private fun matchesMediaType(expected: TmdbCollectionMediaType, actual: String?): Boolean {
        return when (expected) {
            TmdbCollectionMediaType.MOVIE -> actual == "movie"
            TmdbCollectionMediaType.TV -> actual == "tv"
        }
    }

    private fun movieSort(sortBy: String): String {
        return when (sortBy) {
            "first_air_date.desc" -> "primary_release_date.desc"
            TmdbCollectionSort.VOTE_COUNT_DESC.value -> TmdbCollectionSort.VOTE_COUNT_DESC.value
            else -> sortBy.ifBlank { "popularity.desc" }
        }
    }

    private fun tvSort(sortBy: String): String {
        return when (sortBy) {
            "primary_release_date.desc" -> "first_air_date.desc"
            TmdbCollectionSort.VOTE_COUNT_DESC.value -> TmdbCollectionSort.VOTE_COUNT_DESC.value
            else -> sortBy.ifBlank { "popularity.desc" }
        }
    }

    private fun imageUrl(path: String?, size: String): String? {
        val clean = path?.takeIf { it.isNotBlank() } ?: return null
        return "https://image.tmdb.org/t/p/$size$clean"
    }
}
