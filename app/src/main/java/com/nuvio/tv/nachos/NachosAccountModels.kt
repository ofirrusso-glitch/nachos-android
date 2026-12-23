package com.nuvio.tv.nachos

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * A signed-in Nachos account on the Nachos backend (Supabase). The access token is short-lived;
 * the refresh token renews it and stops working when the owner turns the account off.
 */
@Serializable
data class NachosSession(
    val userId: String,
    val userName: String,
    val accessToken: String,
    val refreshToken: String,
    /** Milliseconds since 1970 when the access token stops working. */
    val expiresAt: Long
) {
    override fun toString(): String = "NachosSession(user=$userName)"
}

/** What the owner set up for this person, as returned by nachos_config(). */
@Serializable
data class NachosConfig(
    val version: Long = 0,
    val account: NachosConfigAccount = NachosConfigAccount(),
    val preferences: JsonObject = JsonObject(emptyMap()),
    val mediaServers: List<NachosMediaServerRef> = emptyList(),
    val iptv: List<NachosIptvSource> = emptyList(),
    val addons: List<NachosAddonRef> = emptyList(),
    val app: NachosAppSettings? = null,
    val permissions: NachosPermissions = NachosPermissions(),
    val profiles: List<NachosProfileRef> = emptyList()
)

/** Settings the owner sets once in the dashboard for every app. */
@Serializable
data class NachosAppSettings(
    val tmdbKey: String = "",
    /** The owner's MDBList key (curated lists); empty: none. */
    val mdblistKey: String = "",
    /** Web address of the QR sign-in page (link.html). */
    val linkPage: String = "",
    /** Poster address with {imdb_id}/{tmdb_id} (PostersPlus…); empty = BetterPosters. */
    val posterPattern: String = "",
    /** Fingerprint of the owner's collections (fetched separately when it changes); empty = built-in. */
    val collectionsVersion: String = "",
    /** Profile pictures the owner uploaded; empty = the app's own. */
    val avatars: List<NachosAvatarRef> = emptyList(),
    /** Telegram app id and hash (my.telegram.org) for signing in to Telegram on the TV; empty: off. */
    val telegramApiId: String = "",
    val telegramApiHash: String = "",
    /** Public Telegram channels (usernames, comma or space separated) searched for subtitles. */
    val telegramSubChannels: String = "",
    /** The Home screen the owner published in the dashboard (rows and their order); null: built-in. */
    val homeLayout: kotlinx.serialization.json.JsonElement? = null,
    /** The design of every poster (dashboard → Posters); null: the app's own. */
    val posterStyle: kotlinx.serialization.json.JsonElement? = null,
    /** "all" or "server"; a server from before v30 says nothing, and then it's as it was. */
    val collectionTitles: String = "server"
)

/** What this person may do. Missing (an older server): everything. */
@Serializable
data class NachosPermissions(val downloads: Boolean = true)

/** A profile picture in the backend's "nachos-avatars" storage bucket. */
@kotlinx.serialization.Serializable
data class NachosAvatarRef(
    val id: String = "",
    val name: String = "",
    val category: String = "",
    val path: String = ""
)

/** One of the account's profiles, as kept on the backend (the same on every TV). */
@Serializable
data class NachosProfileRef(
    val id: Int,
    val name: String,
    val color: String = "#1E88E5",
    val avatarId: String? = null,
    val kids: Boolean = false
)

@Serializable
data class NachosTaste(
    /** "movie:tmdb:<id>" or "series:tmdb:<id>". */
    val item: String,
    val signal: Int,
    val at: String? = null
)

/** A QR sign-in code and the secret only this TV knows. */
data class NachosLinkCode(val code: String, val secret: String, val expiresInSec: Long)

@Serializable
data class NachosConfigAccount(
    val username: String = "",
    val displayName: String = "",
    val language: String = "he",
    val expiresAt: String? = null
)

/**
 * A media server assigned to this person. Normally its login stays on the backend; servers the
 * owner marked "sign in from the device" (home network only) carry username and password.
 */
@Serializable
data class NachosMediaServerRef(
    val assignmentId: String,
    /** "jellyfin" or "emby". */
    val kind: String,
    val name: String = "",
    val address: String = "",
    val priority: Int = 100,
    val username: String = "",
    val password: String = ""
) {
    val signsInOnDevice: Boolean get() = username.isNotEmpty()
    override fun toString(): String = "NachosMediaServerRef(name=$name, kind=$kind)"
}

/** How one assigned source is doing on this device, for Settings → Nachos account. */
data class NachosSourceStatus(
    val name: String,
    /** jellyfin, emby, iptv_m3u, iptv_xtream or stremio_addon. */
    val kind: String,
    val state: State,
    /** Backend or app code explaining a problem, e.g. server_unreachable. */
    val problem: String? = null,
    /** IPTV: channels loaded so far (0 while the first download runs). */
    val channelCount: Int = 0,
    /** IPTV: the guide couldn't be loaded; the provider's answer (e.g. "HTTP 403"), shown as is. */
    val guideProblem: String? = null
) {
    enum class State { WORKING, PROBLEM, WAITING_FOR_FEATURE }
}

@Serializable
data class NachosIptvSource(
    val assignmentId: String,
    /** "iptv_m3u" or "iptv_xtream". */
    val kind: String,
    val name: String = "",
    val url: String = "",
    val username: String = "",
    val password: String = "",
    val epgUrl: String = "",
    /** Set in the dashboard for providers that only answer some apps. Blank: automatic. */
    val userAgent: String = "",
    val priority: Int = 100
) {
    override fun toString(): String = "NachosIptvSource(name=$name, kind=$kind)"
}

@Serializable
data class NachosAddonRef(
    val assignmentId: String,
    val name: String = "",
    val url: String = "",
    val priority: Int = 100
) {
    override fun toString(): String = "NachosAddonRef(name=$name)"
}

/** A media-server token the backend obtained for this device. */
@Serializable
data class NachosMediaToken(
    val kind: String,
    val address: String,
    val accessToken: String,
    val userId: String,
    val userName: String = "",
    val serverId: String = "",
    val serverName: String = ""
) {
    override fun toString(): String = "NachosMediaToken(server=$serverName)"
}

class NachosAccountException(
    val reason: Reason,
    message: String? = null,
    /** The raw code from the backend (e.g. "server_unreachable"), for status messages. */
    val code: String? = null
) : Exception(message ?: reason.name) {
    enum class Reason {
        /** Wrong name or password. */
        AUTH,
        /** The owner turned the account off. */
        DISABLED,
        /** The access end date passed. */
        EXPIRED,
        /** The account already uses all its allowed devices. */
        DEVICE_LIMIT,
        /** The owner signed this device out. */
        DEVICE_REVOKED,
        /** This device is not registered yet (handled internally). */
        DEVICE_NOT_REGISTERED,
        /** Signed in to the backend, but the owner deleted the Nachos account. */
        NO_ACCOUNT,
        /** Too many wrong passwords; sign-in pauses for a while. */
        TOO_MANY_ATTEMPTS,
        /** The session can no longer be renewed; sign in again. */
        SESSION_ENDED,
        /** The app was built without the backend address or key. */
        NOT_CONFIGURED,
        /** A media server refused or could not be reached. */
        MEDIA_SERVER,
        UNREACHABLE,
        FAILED;

        companion object {
            /** Maps the codes the backend sends (see 01_nachos_schema.sql and the nachos function). */
            fun fromCode(code: String?): Reason? = when (code?.trim()) {
                "bad_credentials" -> AUTH
                "account_disabled" -> DISABLED
                "account_expired" -> EXPIRED
                "device_limit" -> DEVICE_LIMIT
                "device_revoked" -> DEVICE_REVOKED
                "device_not_registered" -> DEVICE_NOT_REGISTERED
                "no_account" -> NO_ACCOUNT
                "too_many_attempts" -> TOO_MANY_ATTEMPTS
                "not_signed_in" -> SESSION_ENDED
                "server_not_configured" -> NOT_CONFIGURED
                "no_such_server", "no_server_login", "server_unreachable", "server_redirects",
                "server_login_rejected", "server_error" -> MEDIA_SERVER
                else -> null
            }
        }
    }

    /** True when the account cannot be used any more on this device and its sources must go. */
    val endsAccess: Boolean
        get() = reason == Reason.DISABLED || reason == Reason.EXPIRED || reason == Reason.DEVICE_REVOKED ||
            reason == Reason.NO_ACCOUNT || reason == Reason.SESSION_ENDED || reason == Reason.DEVICE_LIMIT
}

/** Where and how to call a backend server function as the signed-in person. Holds the session token: never log it. */
data class NachosBackendAccess(val url: String, val headers: Map<String, String>) {
    override fun toString(): String = "NachosBackendAccess($url)"
}
