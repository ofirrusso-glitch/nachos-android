package com.nuvio.tv.nachos

import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.AddonStreams
import com.nuvio.tv.domain.model.Stream

/**
 * StreamGram (videos from the owner's Telegram channels) is a backup: its videos are used only when no
 * other source has the title. The exception is a "Hebrew Dubbed" copy, which is always offered.
 */
object NachosStreamGram {
    const val ADDON_ID = "community.telegram-stream-addon"
    /** Asked alongside the other sources; this is the longest anyone waits for it. */
    const val TIMEOUT_MS = 20_000L
    /** After it didn't answer (the computer it runs on is asleep, say), wait much less for a while. */
    private const val SHORT_TIMEOUT_MS = 10_000L
    private const val SHORT_FOR_MS = 2 * 60_000L
    @Volatile private var silentAt = 0L

    fun waitMs(now: Long = System.currentTimeMillis()): Long = if (now - silentAt < SHORT_FOR_MS) SHORT_TIMEOUT_MS else TIMEOUT_MS
    fun answered(ok: Boolean, now: Long = System.currentTimeMillis()) { silentAt = if (ok) 0L else now }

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
        if (!anyPlayable(others)) return groups
        // Telegram stays a backup, except its Hebrew-dubbed copies: they are another version.
        return groups.mapNotNull { group ->
            if (group.addonName !in names) group
            else NachosDub.dubbed(group.streams).takeIf { it.isNotEmpty() }?.let { group.copy(streams = it) }
        }
    }
}
