package com.nuvio.tv.nachos

import android.content.Context
import com.nuvio.tv.domain.model.MetaPreview
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Name, poster, genres and rating of titles known only by their number ("movie:tmdb:603"), in the app's
 * language, kept on this TV: a liked title, or a history entry that came from another device.
 */
@Singleton
class NachosTitleCards @Inject constructor(@ApplicationContext context: Context) {
    private val store = NachosRowStore(File(context.filesDir, "nachos_titles"))
    private val known = ConcurrentHashMap<String, ConcurrentHashMap<String, MetaPreview>>()
    private val lock = Mutex()

    /** What is kept already, at once. */
    suspend fun kept(language: String): Map<String, MetaPreview> = withContext(Dispatchers.IO) { cards(language) }

    /** The same with [titles] asked for as far as they weren't known. */
    suspend fun of(titles: List<String>, language: String): Map<String, MetaPreview> = withContext(Dispatchers.IO) {
        lock.withLock {
            val cards = cards(language)
            val missing = titles.distinct().filter { !cards.containsKey(it) }.mapNotNull { title ->
                val (kind, source, number) = title.split(':').takeIf { it.size == 3 } ?: return@mapNotNull null
                number.toIntOrNull()?.takeIf { source == "tmdb" }?.let { (kind == "series") to it }
            }.take(AT_ONCE)
            if (missing.isNotEmpty()) {
                nachosPickedTitles(missing, language).forEach { cards[key(it)] = it }
                val now = System.currentTimeMillis()
                store.write(language, NachosRowContent(cards.values.toList().takeLast(KEPT), false, store.read(language)?.at ?: now))
            }
            HashMap(cards)
        }
    }

    private fun cards(language: String): ConcurrentHashMap<String, MetaPreview> = known.getOrPut(language) {
        // Ratings and posters move slowly; everything is read again after two weeks.
        val row = store.read(language)?.takeIf { System.currentTimeMillis() - it.at < FRESH_MS }
        ConcurrentHashMap<String, MetaPreview>().apply { row?.items?.forEach { put(key(it), it) } }
    }

    private fun key(m: MetaPreview) = "${NachosIds.kind(m.rawType)}:${m.id}"

    private companion object {
        const val AT_ONCE = 120
        const val KEPT = 600
        const val FRESH_MS = 14L * 24 * 3_600_000
    }
}
