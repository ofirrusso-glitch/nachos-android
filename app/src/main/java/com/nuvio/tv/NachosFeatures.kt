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
}
