package com.nuvio.tv.core.player

import com.nuvio.tv.domain.model.Stream

/**
 * Nachos: which version plays when someone presses Play, without a list of sources.
 *
 *  1. 1080p, 20 GB or smaller
 *  2. 4K, 20 GB or smaller
 *  3. 1080p or 4K bigger than 20 GB (only when there's nothing in 1 and 2)
 *  4. otherwise the highest quality there is (720p, 480p, …)
 *
 * In each step the smaller file wins (two 1080p copies: the lighter one). A file whose size
 * isn't known comes after the ones with a known size in its step. People can still switch
 * quality in the player; [bestFor] picks the version for a chosen quality with the same rules.
 */
object NachosStreamChoice {
    const val SIZE_LIMIT_BYTES = 20L * 1024 * 1024 * 1024

    /** The quality steps people can choose from in the player, best first. */
    enum class Quality(val height: Int, val label: String) {
        UHD(2160, "4K"), FHD(1080, "1080p"), HD(720, "720p"), SD(480, "480p")
    }

    fun pick(streams: List<Stream>): Stream? {
        if (streams.isEmpty()) return null
        val known = streams.map { it to info(it) }
        fun step(filter: (Info) -> Boolean): Stream? =
            known.filter { filter(it.second) }
                .sortedWith(compareBy<Pair<Stream, Info>>({ it.second.size == null }, { it.second.size ?: Long.MAX_VALUE }))
                .firstOrNull()?.first
        fun small(i: Info) = i.size != null && i.size <= SIZE_LIMIT_BYTES
        return step { it.height == 1080 && small(it) }
            ?: step { it.height == 2160 && small(it) }
            ?: step { it.height == 1080 && it.size == null }
            ?: step { it.height == 2160 && it.size == null }
            ?: step { it.height == 1080 }
            ?: step { it.height == 2160 }
            ?: known.filter { it.second.height > 0 }.maxByOrNull { it.second.height }?.let { best ->
                step { it.height == best.second.height }
            }
            ?: step { true }
    }

    /** The version to play for one chosen quality (smaller first, 20 GB or less preferred). */
    fun bestFor(streams: List<Stream>, quality: Quality): Stream? {
        val matching = streams.filter { info(it).height == quality.height }
        if (matching.isEmpty()) return null
        return matching.sortedWith(
            compareBy<Stream>(
                { (info(it).size ?: 0L) > SIZE_LIMIT_BYTES },
                { info(it).size == null },
                { info(it).size ?: Long.MAX_VALUE }
            )
        ).first()
    }

    /** The qualities available for this title, best first. */
    fun qualities(streams: List<Stream>): List<Quality> {
        val heights = streams.map { info(it).height }.toSet()
        return Quality.entries.filter { it.height in heights }
    }

    fun qualityOf(stream: Stream?): Quality? = stream?.let { s -> Quality.entries.firstOrNull { it.height == info(s).height } }

    data class Info(val height: Int, val size: Long?)

    fun info(stream: Stream): Info {
        val text = listOfNotNull(
            stream.quality, stream.name, stream.title, stream.description,
            stream.behaviorHints?.filename
        ).joinToString(" ")
        val height = when {
            stream.qualityValue >= 2000 -> 2160
            stream.qualityValue in 1000..1999 -> 1080
            stream.qualityValue in 700..999 -> 720
            stream.qualityValue in 1..699 -> 480
            RES_4K.containsMatchIn(text) -> 2160
            RES_1080.containsMatchIn(text) -> 1080
            RES_720.containsMatchIn(text) -> 720
            RES_SD.containsMatchIn(text) -> 480
            else -> 0
        }
        val size = stream.behaviorHints?.videoSize?.takeIf { it > 0 } ?: parseSize(text)
        return Info(height, size)
    }

    private val RES_4K = Regex("""(?i)\b(2160p|4k|uhd)\b""")
    private val RES_1080 = Regex("""(?i)\b1080[pi]?\b|\bfhd\b""")
    private val RES_720 = Regex("""(?i)\b720p?\b""")
    private val RES_SD = Regex("""(?i)\b(480p|576p|360p|sd)\b""")
    private val SIZE = Regex("""(?i)(\d+(?:[.,]\d+)?)\s*(TB|GB|GiB|MB|MiB)\b""")

    private fun parseSize(text: String): Long? {
        val m = SIZE.find(text) ?: return null
        val number = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return null
        val unit = when (m.groupValues[2].uppercase()) {
            "TB" -> 1024.0 * 1024 * 1024 * 1024
            "GB", "GIB" -> 1024.0 * 1024 * 1024
            else -> 1024.0 * 1024
        }
        return (number * unit).toLong()
    }
}
