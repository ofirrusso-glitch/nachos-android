package com.nuvio.tv.nachos

import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.repository.AddonRepository
import com.nuvio.tv.domain.repository.StreamRepository
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * Hebrew-dubbed copies in the owner's Telegram channels, marked "Hebrew Dubbed" in the file name (or
 * the caption, once StreamGram passes it on). They are a second version of the same film or episode:
 * offered beside the media server's copy, never hidden by it.
 */
object NachosDub {
    /** The label, with the spaces file names often replace by dots, dashes or underscores. */
    private val LABEL = Regex("(?i)(?<![A-Za-z])hebrew[ ._\\-\u2013]+dubbed(?![A-Za-z])")
    /** StreamGram's address of a Telegram video: /watch/<kind>/<id>[/<hash>]/<message>. */
    private val WATCH = Regex("/watch/(?:(?:channel|user)/-?\\d+/-?\\d+|(?:chat|self)/-?\\d+)/\\d+")

    /** The version last chosen in the dialog; the next episode keeps it. */
    @Volatile var preferDubbed = false

    fun isTelegram(url: String?): Boolean = url != null && WATCH.containsMatchIn(url.substringBefore('?'))

    fun isDubbed(stream: Stream): Boolean = isTelegram(stream.url) &&
        listOfNotNull(stream.name, stream.title, stream.description, stream.behaviorHints?.filename)
            .any { LABEL.containsMatchIn(it) }

    /** Is there a real choice: a dubbed copy and another one that can be played? */
    fun hasBoth(streams: List<Stream>): Boolean =
        streams.any(::isDubbed) && streams.any { !isDubbed(it) && NachosStreamGram.playable(it) }

    fun dubbed(streams: List<Stream>): List<Stream> = streams.filter(::isDubbed)
    fun regular(streams: List<Stream>): List<Stream> = streams.filterNot(::isDubbed)

    /** The streams of the preferred version; everything when there's only one version. */
    fun prefer(streams: List<Stream>, dubbedWanted: Boolean = preferDubbed): List<Stream> =
        if (!hasBoth(streams)) streams else if (dubbedWanted) dubbed(streams) else regular(streams)

    /** Asks StreamGram about one title. False at once when StreamGram isn't installed. */
    suspend fun available(addons: AddonRepository, streams: StreamRepository, installed: List<Addon>, type: String, videoId: String): Boolean =
        installed.filter(NachosStreamGram::isStreamGram).any { addon ->
            val answer = kotlinx.coroutines.withTimeoutOrNull(NachosStreamGram.waitMs()) {
                streams.getStreamsFromAddon(addon, type, videoId)
            }
            NachosStreamGram.answered(answer is com.nuvio.tv.core.network.NetworkResult.Success)
            (answer as? com.nuvio.tv.core.network.NetworkResult.Success)?.data.orEmpty().any(::isDubbed)
        }
}

@EntryPoint
@InstallIn(SingletonComponent::class)
interface NachosDubEntryPoint {
    fun addonRepository(): AddonRepository
    fun streamRepository(): StreamRepository
}
