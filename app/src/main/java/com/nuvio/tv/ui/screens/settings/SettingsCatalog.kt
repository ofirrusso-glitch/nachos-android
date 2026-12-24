package com.nuvio.tv.ui.screens.settings

internal enum class SettingsRailGroup {
    YOU,
    LOOK,
    WATCH,
    EXTRAS,
    SERVICES,
    SYSTEM
}

internal enum class SettingsCategory(val group: SettingsRailGroup) {
    SEARCH(SettingsRailGroup.YOU),
    ACCOUNT(SettingsRailGroup.YOU),
    // Profiles & Sync: Nuvio's profiles, sync to other devices and backups on one page.
    SHARING(SettingsRailGroup.YOU),
    PROFILES(SettingsRailGroup.YOU),
    WATCH_PARTY(SettingsRailGroup.YOU),
    APPEARANCE(SettingsRailGroup.LOOK),
    SIDE_MENU(SettingsRailGroup.LOOK), // Live TV fork
    CONTENT_DISCOVERY(SettingsRailGroup.WATCH),
    PLAYBACK(SettingsRailGroup.WATCH),
    SUBTITLES(SettingsRailGroup.WATCH), // Nachos
    LIVE_TV(SettingsRailGroup.EXTRAS), // Live TV fork
    ON_DEMAND(SettingsRailGroup.EXTRAS), // Live TV fork
    SPORTS(SettingsRailGroup.EXTRAS), // Live TV fork
    MUSIC(SettingsRailGroup.EXTRAS),
    NUTUBE(SettingsRailGroup.EXTRAS),
    CALENDAR(SettingsRailGroup.EXTRAS), // Live TV fork
    VPN(SettingsRailGroup.EXTRAS),
    INTEGRATION(SettingsRailGroup.SERVICES),
    TRACKING(SettingsRailGroup.SERVICES),
    // Nachos: what belongs to this TV and stays on it comes last (the same order in every Nachos app).
    LAYOUT(SettingsRailGroup.SYSTEM),
    REMOTE_BUTTONS(SettingsRailGroup.SYSTEM), // Live TV fork
    ADVANCED(SettingsRailGroup.SYSTEM),
    ABOUT(SettingsRailGroup.SYSTEM),
    DEBUG(SettingsRailGroup.SYSTEM),
    EXPERIENCE(SettingsRailGroup.SYSTEM)
}

internal fun visibleSettingsCategories(
    isPrimaryProfile: Boolean,
    isEssentialMode: Boolean,
    isDebugBuild: Boolean,
    isWatchPartyAvailable: Boolean = false,
    canManageSources: Boolean = true
): List<SettingsCategory> = SettingsCategory.entries.filter { category ->
    when (category) {
        // Nachos: the Nachos account page (who is signed in, sources and their status).
        SettingsCategory.ACCOUNT -> true // every profile, as on Apple
        // Manage Profiles lives on Profiles & Sync now.
        SettingsCategory.PROFILES -> false
        SettingsCategory.WATCH_PARTY -> isWatchPartyAvailable
        SettingsCategory.DEBUG -> isDebugBuild && !isEssentialMode
        SettingsCategory.EXPERIENCE -> false
        // Nachos: add-ons, media servers and plugins are set by the owner in the Nachos dashboard.
        SettingsCategory.CONTENT_DISCOVERY -> canManageSources
        // Nachos: features not offered (Nuvio account sync, VPN, sports hub, provider movies,
        // music, videos). Their code stays; switches are in NachosFeatures.
        SettingsCategory.SHARING -> com.nuvio.tv.NachosFeatures.NUVIO_SYNC
        SettingsCategory.VPN -> com.nuvio.tv.NachosFeatures.VPN
        SettingsCategory.SPORTS -> com.nuvio.tv.NachosFeatures.SPORTS
        SettingsCategory.ON_DEMAND -> com.nuvio.tv.NachosFeatures.ON_DEMAND
        SettingsCategory.MUSIC -> com.nuvio.tv.NachosFeatures.MUSIC
        SettingsCategory.NUTUBE -> com.nuvio.tv.NachosFeatures.VIDEOS && com.nuvio.tv.mediaextras.VIDEOS_AVAILABLE
        // Nachos: no calendar, no tracking services, and the top menu replaces the sidebar.
        SettingsCategory.CALENDAR -> com.nuvio.tv.NachosFeatures.CALENDAR
        SettingsCategory.TRACKING -> false
        SettingsCategory.SIDE_MENU -> !com.nuvio.tv.NachosFeatures.TOP_NAV
        // Nachos: the basics are the owner's (dashboard): player engine, sources, quality rules,
        // subtitle providers, API keys and technical options. People keep the look-and-feel pages, and
        // Playback and Subtitles hold the choices that follow them to every device.
        SettingsCategory.INTEGRATION, SettingsCategory.ADVANCED ->
            com.nuvio.tv.NachosFeatures.TECHNICAL_SETTINGS
        else -> true
    }
}

internal fun List<SettingsCategory>.startsNewGroup(index: Int): Boolean =
    index > 0 && this[index - 1].group != this[index].group
