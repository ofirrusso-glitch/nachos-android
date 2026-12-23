package com.nuvio.tv

/**
 * Nachos switches for Nuvio features this build does not offer. The code behind them stays in
 * place so later merges from Nuvio stay small; only the entry points are hidden.
 */
object NachosFeatures {
    /** Debrid services (Real-Debrid, Premiumize, TorBox…). */
    const val DEBRID = false

    /** Built-in Usenet. */
    const val USENET = false

    /** Torrent / P2P streaming. */
    const val P2P = false

    /** Nuvio account sync, backups and Profiles & Sync page (Nachos accounts replace it). */
    const val NUVIO_SYNC = false

    /** Built-in VPN (Nuvio + IPTV). */
    const val VPN = false

    /** Sports hub (Nuvio + IPTV). */
    const val SPORTS = false

    /** The IPTV provider's movies and series (On Demand). */
    const val ON_DEMAND = false

    /** Music and YouTube-style videos. */
    const val MUSIC = false
    const val VIDEOS = false

    /** Multiview and recordings/downloads stay on (owner's choice). */
    const val MULTIVIEW = true
    const val RECORDINGS = true

    /**
     * Live TV playlists, guides, add-ons and source settings. Off: the owner sets them in the
     * dashboard and people can't see (or change) addresses, logins or where things come from.
     */
    const val LIVE_SOURCES_EDITABLE = false

    /** The full list of sources before playing. Off: Nachos picks one; people only choose a quality. */
    const val SOURCE_LIST = false

    /** Player engine, buffering, decoder and other technical settings. Off for people. */
    const val TECHNICAL_SETTINGS = false

    /** Home rows only from the connected media server (playable titles), when there is one. */
    const val HOME_FROM_SERVER_ONLY = true

    /** The media server's library rows ("4K Movies", "Shows"…) on Home. Off: Home is for exploring
     *  (TMDB rows and collections); the libraries stay in the Library screen. */
    const val SERVER_LIBRARY_ROWS_ON_HOME = false

    /** The main menu as a bar at the top (instead of the side menu). */
    const val TOP_NAV = true

    /** Live channels from Stremio add-ons (off: live TV only from the owner's playlists). */
    const val ADDON_LIVE_CHANNELS = false

    /** Live TV opens straight on the guide, without the Guide / Channels tabs. */
    const val LIVE_GUIDE_ONLY = true

    /** Live TV uses the fork's original screens (guide with catch-up, its player), in Hebrew. */
    const val LIVE_CLASSIC = true

    /**
     * Picking a source by hand (long-press "Play manually", the source list). Off: Play always
     * starts the best source automatically; the list can't be reached.
     */
    const val MANUAL_SOURCE = false

    /** Downloading movies and episodes. Off on TV: downloads are for phones and tablets only. */
    const val DOWNLOADS = false

    /** TheTVDB for Israeli titles: built, and switched off until the owner wants it (the server has its own switch). */
    const val TVDB = false

    /** Live TV: OK while watching opens the channel list (off: OK shows the bar; Left/Right open the list). */
    const val LIVE_OK_CHANNEL_LIST = false

    /** Live TV guide in the Nachos look: flat near-black, charcoal rounded tiles, light focus, no glow. */
    const val LIVE_NACHOS_LOOK = true

    /** The TV calendar (menu page, the bell and "next episode" line on a title). */
    const val CALENDAR = false

    /** Profile pictures from the app's own set (Nachos avatars) instead of Nuvio's online catalog. */
    const val NACHOS_AVATARS = true

    /** A folder with movies and shows opens with a Movies / Shows switch, one kind at a time. */
    const val FOLDER_TYPE_TABS = true
}
