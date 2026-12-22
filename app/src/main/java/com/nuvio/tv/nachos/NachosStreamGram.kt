package com.nuvio.tv.nachos

import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.AddonStreams
import com.nuvio.tv.domain.model.Stream

/**
 * StreamGram (videos from the owner's Telegram channels) is the last source: it is asked only when no
 * other source has the title, and its videos are used only when there are no others.
 */
object NachosStreamGram {
    const val ADDON_ID = "community.telegram-stream-addon"
    /** Asked last, so nobody waits long for it. */
    const val TIMEOUT_MS = 20_000L

    fun isStreamGram(addon: Addon): Boolean = addon.id == ADDON_ID

    /** Something the player can really play (not a web page or an empty entry). */
    fun playable(stream: Stream): Boolean =
        !stream.url.isNullOrBlank() || !stream.infoHash.isNullOrBlank() || !stream.ytId.isNullOrBlank() ||
            !stream.nzbUrl.isNullOrBlank() || stream.clientResolve != null || stream.serverTarget != null

    fun anyPlayable(groups: List<AddonStreams>): Boolean = groups.any { group -> group.streams.any(::playable) }

    /**
     * The videos in its answer. An address with "/tag/" in its path is StreamGram's link for labelling
     * a video, not a video: never listed and never played.
     */
    fun videos(streams: List<Stream>): List<Stream> = streams.filter { stream ->
        val url = stream.url
        !url.isNullOrBlank() && !url.substringBefore('?').substringBefore('#').contains("/tag/", ignoreCase = true)
    }

    /** Its group goes when any other source has something to play (one that came back after a retry). */
    fun onlyAsLastResort(groups: List<AddonStreams>, addons: List<Addon>): List<AddonStreams> {
        val names = addons.filter(::isStreamGram).map { it.displayName }.toSet()
        if (names.isEmpty() || groups.none { it.addonName in names }) return groups
        val others = groups.filterNot { it.addonName in names }
        return if (anyPlayable(others)) others else groups
    }
}
