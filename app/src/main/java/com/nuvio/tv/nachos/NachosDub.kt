package com.nuvio.tv.nachos

import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.repository.AddonRepository
import com.nuvio.tv.domain.repository.StreamRepository
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * Hebrew-dubbed copies in the owner's Telegram channels, marked "Hebrew Dubbed" in the text sent
 * with the video (never the file name). They are a second version of the same film or episode:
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
        listOfNotNull(stream.name, stream.title, stream.description)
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
    suspend fun available(addons: AddonRepository, streams: StreamRepository, installed: List<Addon>, type: String, videoId: String): Boolean {
        val grams = installed.filter(NachosStreamGram::isStreamGram)
        if (grams.isEmpty()) return false
        // Seen before: known at once; the search for sources checks it again.
        if (NachosDubMemory.has(videoId)) return true
        for (addon in grams) {
            val answer = kotlinx.coroutines.withTimeoutOrNull(NachosStreamGram.waitMs()) {
                streams.getStreamsFromAddon(addon, type, videoId)
            }
            NachosStreamGram.answered(answer is com.nuvio.tv.core.network.NetworkResult.Success)
            val found = (answer as? com.nuvio.tv.core.network.NetworkResult.Success)?.data.orEmpty()
            NachosDubMemory.learn(videoId, found)
            if (found.any(::isDubbed)) return true
        }
        return false
    }
}

/**
 * The films and episodes known to have a Hebrew-dubbed copy ("tt…" or "tt…:season:episode"). Kept on the
 * device and shared by the account (4-nachos-dubbed.sql), so no title has to be found twice. No links.
 */
object NachosDubMemory {
    private val ITEM = Regex("^tt\\d{5,12}(:\\d{1,4}:\\d{1,5})?$")
    @Volatile private var prefs: android.content.SharedPreferences? = null

    fun init(context: android.content.Context) {
        if (prefs == null) prefs = context.applicationContext.getSharedPreferences("nachos_dubbed", android.content.Context.MODE_PRIVATE)
    }

    private fun read(key: String): Set<String> = prefs?.getStringSet(key, null)?.toSet().orEmpty()
    private fun write(key: String, value: Set<String>) { prefs?.edit()?.putStringSet(key, value)?.apply() }

    fun has(item: String): Boolean = item in read("known")
    fun known(): Set<String> = read("known")
    fun gone(): Set<String> = read("gone")

    /** From StreamGram's answer. Forgotten only when other copies answered: an empty answer can be a failed search. */
    @Synchronized fun learn(item: String, streams: List<Stream>) {
        if (!ITEM.matches(item) || streams.isEmpty()) return
        val dubbed = streams.any(NachosDub::isDubbed)
        if (dubbed == has(item)) return
        if (dubbed) { write("known", known() + item); write("gone", gone() - item) }
        else { write("known", known() - item); write("gone", gone() + item) }
    }

    /** The account's list came: everything on it but what this device just found gone. */
    @Synchronized fun merge(remote: Set<String>, sentGone: Set<String>) {
        write("known", known() + (remote - gone() - sentGone))
        write("gone", gone() - sentGone)
    }
}

@EntryPoint
@InstallIn(SingletonComponent::class)
interface NachosDubEntryPoint {
    fun addonRepository(): AddonRepository
    fun streamRepository(): StreamRepository
}
