package com.nuvio.tv.nachos

import com.nuvio.tv.data.mediaserver.ServerCatalog
import com.nuvio.tv.data.mediaserver.ServerConnection
import com.nuvio.tv.data.mediaserver.ServerIndexEntry
import com.nuvio.tv.data.mediaserver.ServerItemRef
import com.nuvio.tv.data.mediaserver.ServerMatcher
import com.nuvio.tv.data.mediaserver.ServerMediaKind
import com.nuvio.tv.data.mediaserver.ServerRepository
import com.nuvio.tv.data.mediaserver.ServerTitle
import com.nuvio.tv.data.remote.api.TmdbApi
import java.text.Normalizer
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/** Comparing what a person typed with a title's names, in Hebrew and English (the same rules as on Apple). */
object NachosTitleWords {
    /** Points, quote marks, geresh and direction marks don't count; a doubled ו or י is one. */
    fun words(text: String): List<String> {
        val kept = StringBuilder()
        for (c in Normalizer.normalize(text, Normalizer.Form.NFKD)) {
            when (c.code) {
                0x05BE -> kept.append(' ')
                in 0x0591..0x05C7, in 0x0300..0x036F, in 0x200B..0x200F, in 0x202A..0x202E, in 0x2066..0x2069 -> Unit
                0x05F3, 0x05F4, 0x27, 0x2018, 0x2019, 0x22, 0x201C, 0x201D, 0x60, 0xB4 -> Unit
                0x26 -> kept.append(" and ")
                else -> kept.append(if (c.isLetterOrDigit()) c.lowercaseChar() else ' ')
            }
        }
        return kept.toString().replace("וו", "ו").replace("יי", "י").split(' ').filter { it.isNotEmpty() }
    }

    /** Without the Hebrew "the" / "and" in front, when enough of the word is left. */
    fun bare(word: String): String = if (word.length > 3 && (word[0] == 'ה' || word[0] == 'ו')) word.substring(1) else word

    /** Every word typed begins a word of one of the title's names. One short word must be a whole one. */
    fun matches(typed: List<String>, names: List<String>): Boolean {
        if (typed.isEmpty()) return false
        val all = names.flatMap(::words)
        if (typed.size == 1 && typed[0].length < 3) return names.any { words(it) == typed }
        return typed.all { w -> all.any { it.startsWith(w) || bare(it).startsWith(bare(w)) } }
    }
}

/**
 * What the media server's own search doesn't find. It looks for the exact letters in the one name each
 * title has there, so "הכוכב הבא" found nothing when the server calls it "The Next Star", and a title
 * with a quote mark or points in its name was missed too. The server's own list still decides what is
 * there: TMDB only says which titles a name belongs to, and a title that isn't on the server isn't shown.
 */
@Singleton
class NachosServerSearch @Inject constructor(
    private val matcher: ServerMatcher,
    private val repository: ServerRepository,
    private val tmdbApi: TmdbApi
) {
    /** Titles on [connection] for [query] besides the ones the server found itself ([already]: their ids). */
    suspend fun more(connection: ServerConnection, kind: ServerMediaKind, query: String, already: Set<String>, limit: Int): List<ServerTitle> = coroutineScope {
        val typed = NachosTitleWords.words(query)
        if (typed.isEmpty()) return@coroutineScope emptyList()
        val byName = async { matcher.titlesWhere(connection, kind) { NachosTitleWords.matches(typed, it.names) } }
        val byMeaning = async {
            val ids = tmdbIds(kind, query)
            if (ids.isEmpty()) emptyList()
            else matcher.titlesWhere(connection, kind) { it.ids.tmdb != null && it.ids.tmdb in ids }.sortedBy { ids.indexOf(it.ids.tmdb) }
        }
        (byName.await() + byMeaning.await()).distinctBy { it.itemId }
            .filterNot { ServerItemRef(connection.id, it.itemId).encode() in already }
            .take(minOf(limit, AT_MOST))
            .map { entry -> async { title(connection, kind, entry) } }
            .awaitAll().filterNotNull()
    }

    /** The whole title, asked for by the name the server itself uses. */
    private suspend fun title(connection: ServerConnection, kind: ServerMediaKind, entry: ServerIndexEntry): ServerTitle? {
        val id = ServerItemRef(connection.id, entry.itemId).encode()
        val name = entry.names.firstOrNull { it.isNotBlank() } ?: return null
        return try {
            repository.call(connection.id) { provider, session ->
                provider.search(session, kind, connection.selectedLibraries(kind), name, SAME_NAME)
            }.firstOrNull { it.preview.id == id }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    /** TMDB's search knows a title's names in every language, and its other names. */
    private suspend fun tmdbIds(kind: ServerMediaKind, query: String): List<Long> = try {
        val path = if (kind == ServerMediaKind.SERIES) "search/tv" else "search/movie"
        tmdbApi.nachosList(path, mapOf("api_key" to NachosKeys.tmdb, "query" to query, "language" to "he-IL", "include_adult" to "false", "page" to "1"))
            .body()?.results.orEmpty().map { it.id.toLong() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        emptyList()
    }

    private companion object {
        const val AT_MOST = 12
        const val SAME_NAME = 20
    }
}
