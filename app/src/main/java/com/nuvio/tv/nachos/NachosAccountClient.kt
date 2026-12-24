package com.nuvio.tv.nachos

import com.nuvio.tv.BuildConfig
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Talks to the Nachos backend. Endpoints (all on the project URL):
 *  - POST /functions/v1/nachos {action:"signin"}            name + password → session
 *  - POST /functions/v1/nachos {action:"media_token"}       Jellyfin/Emby token for this device
 *  - POST /auth/v1/token?grant_type=refresh_token           renew the session
 *  - POST /auth/v1/logout                                   end the session
 *  - POST /rest/v1/rpc/nachos_register_device | nachos_config | nachos_report_error
 * The publishable key is public by design; everything private is checked on the server.
 */
@Singleton
class NachosAccountClient @Inject constructor() {
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS)
        .followRedirects(false)
        .build()
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true }

    private val baseUrl: String get() = BuildConfig.NACHOS_BACKEND_URL.trim().trimEnd('/')
    private val key: String get() = BuildConfig.NACHOS_BACKEND_KEY.trim()

    /** The backend address (public, like the publishable key). */
    val backendUrl: String get() = baseUrl

    val isConfigured: Boolean get() = baseUrl.startsWith("https://") && key.isNotEmpty()

    /** Address of one of the backend's server functions, e.g. "subtitles". */
    fun functionUrl(name: String): String = "$baseUrl/functions/v1/$name"

    /** The public (publishable) key every backend request carries. Not a secret. */
    val publicKey: String get() = key

    suspend fun signIn(username: String, password: String): NachosSession {
        val body = buildJsonObject {
            put("action", "signin")
            put("username", username.trim().lowercase())
            put("password", password)
        }
        val result = post("/functions/v1/nachos", body, token = null).jsonObject
        return session(result, accessKey = "accessToken", refreshKey = "refreshToken", expiresKey = "expiresIn",
            userId = result.string("userId").orEmpty(), userName = username.trim().lowercase())
    }

    /** QR sign-in, step 1: a code to show (in a QR) and a secret only this TV keeps. */
    suspend fun linkStart(deviceName: String, deviceId: String): NachosLinkCode {
        val result = post("/functions/v1/nachos", buildJsonObject {
            put("action", "link_start")
            put("deviceName", deviceName.take(60))
            // So the phone is told when the account has no room for this TV, before the code is used up.
            put("deviceId", deviceId)
        }, token = null).jsonObject
        return NachosLinkCode(
            code = result.string("code") ?: throw NachosAccountException(NachosAccountException.Reason.FAILED, "no code"),
            secret = result.string("secret") ?: throw NachosAccountException(NachosAccountException.Reason.FAILED, "no code"),
            expiresInSec = (result["expiresIn"] as? JsonPrimitive)?.longOrNull ?: 600L
        )
    }

    /** QR sign-in, step 2: null while the phone hasn't approved yet; the session once it has. */
    suspend fun linkPoll(code: NachosLinkCode): NachosSession? {
        val result = post("/functions/v1/nachos", buildJsonObject {
            put("action", "link_poll")
            put("code", code.code)
            put("secret", code.secret)
        }, token = null).jsonObject
        if (result.string("status") != "approved") return null
        return session(result, accessKey = "accessToken", refreshKey = "refreshToken", expiresKey = "expiresIn",
            userId = result.string("userId").orEmpty(), userName = result.string("username").orEmpty())
    }

    /** Saves this account's profiles (the whole list) so every TV shows the same ones. */
    suspend fun saveProfiles(session: NachosSession, profiles: List<NachosProfileRef>) {
        rpc(session, "nachos_save_profiles", buildJsonObject {
            put("p_profiles", json.encodeToJsonElement(kotlinx.serialization.builtins.ListSerializer(NachosProfileRef.serializer()), profiles))
        })
    }

    /** One like (1), love (2), "not for me" (-1) or removal (null) for a profile. */
    suspend fun tasteSet(session: NachosSession, profileId: Int, itemKey: String, signal: Int?) {
        rpc(session, "nachos_taste_set", buildJsonObject {
            put("p_profile", profileId)
            put("p_item", itemKey)
            put("p_signal", signal?.let { JsonPrimitive(it) } ?: kotlinx.serialization.json.JsonNull)
        })
    }

    /** The posters made in the dashboard, as JSON text (only the version when nothing changed). */
    suspend fun postersInUse(session: NachosSession, version: String): String =
        rpc(session, "nachos_posters_in_use", buildJsonObject { put("p_version", version) }).toString()

    /** Tells what this TV really shows of the published collections. */
    suspend fun collectionsShown(session: NachosSession, deviceId: String, version: String, cards: Int, missing: List<String>) {
        rpc(session, "nachos_collections_shown", buildJsonObject {
            put("p_device_id", deviceId)
            put("p_version", version)
            put("p_cards", cards)
            put("p_missing", kotlinx.serialization.json.JsonArray(missing.take(40).map { JsonPrimitive(it.take(80)) }))
        })
    }

    /** The changes (a JSON array) go in, what is newer than [since] comes back, as JSON text. */
    suspend fun sync(session: NachosSession, name: String, profileId: Int, since: Long, changes: String): String =
        rpc(session, name, buildJsonObject {
            put("p_profile", profileId)
            put("p_since", since)
            put("p_changes", json.parseToJsonElement(changes))
        }).toString()

    suspend fun tasteList(session: NachosSession, profileId: Int): List<NachosTaste> {
        val result = rpc(session, "nachos_taste_list", buildJsonObject { put("p_profile", profileId) })
        return json.decodeFromJsonElement(kotlinx.serialization.builtins.ListSerializer(NachosTaste.serializer()), result)
    }

    /** The owner's collections (a Nuvio collections export), as JSON text. */
    suspend fun collections(session: NachosSession): String =
        rpc(session, "nachos_collections", buildJsonObject { }).toString()

    /** Public address of a picture in the backend's storage. */
    fun publicFile(bucket: String, path: String): String =
        "$baseUrl/storage/v1/object/public/$bucket/" + path.split('/').joinToString("/") {
            java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20")
        }

    suspend fun refresh(current: NachosSession): NachosSession {
        val body = buildJsonObject { put("refresh_token", current.refreshToken) }
        val result = try {
            post("/auth/v1/token?grant_type=refresh_token", body, token = null).jsonObject
        } catch (error: NachosAccountException) {
            // An unusable refresh token means the owner ended this session (turned off or deleted).
            if (error.reason == NachosAccountException.Reason.FAILED || error.reason == NachosAccountException.Reason.AUTH) {
                throw NachosAccountException(NachosAccountException.Reason.SESSION_ENDED)
            }
            throw error
        }
        return session(result, accessKey = "access_token", refreshKey = "refresh_token", expiresKey = "expires_in",
            userId = current.userId, userName = current.userName)
    }

    suspend fun signOut(session: NachosSession) {
        runCatching { post("/auth/v1/logout", JsonObject(emptyMap()), session.accessToken) }
    }

    suspend fun registerDevice(session: NachosSession, deviceId: String, model: String, appVersion: String) {
        rpc(session, "nachos_register_device", buildJsonObject {
            put("p_device_id", deviceId)
            put("p_model", model)
            put("p_app_version", appVersion)
        })
    }

    /** Null when the configuration did not change since [knownVersion]. */
    suspend fun config(session: NachosSession, deviceId: String, knownVersion: Long): NachosConfig? {
        val result = rpc(session, "nachos_config", buildJsonObject {
            put("p_device_id", deviceId)
            put("p_known_version", knownVersion)
        }).jsonObject
        if ((result["changed"] as? JsonPrimitive)?.booleanOrNull == false) return null
        return json.decodeFromJsonElement(NachosConfig.serializer(), result)
    }

    suspend fun mediaToken(session: NachosSession, assignmentId: String, deviceId: String, serverDeviceId: String, model: String): NachosMediaToken {
        val body = buildJsonObject {
            put("action", "media_token")
            put("assignmentId", assignmentId)
            put("deviceId", deviceId)
            put("serverDeviceId", serverDeviceId)
            put("model", model)
        }
        return json.decodeFromJsonElement(NachosMediaToken.serializer(), post("/functions/v1/nachos", body, session.accessToken))
    }

    /** The titles people watch today, by TMDB number, in order. */
    suspend fun today(session: NachosSession): String =
        post("/functions/v1/nachos", buildJsonObject { put("action", "today") }, session.accessToken).toString()

    /** Many titles in one request (see [NachosTitleCards]). */
    suspend fun cards(session: NachosSession, titles: List<String>, language: String, onlyRating: Boolean): String =
        post("/functions/v1/nachos", buildJsonObject {
            put("action", "cards")
            put("language", language)
            if (onlyRating) put("fields", "rating")
            put("titles", kotlinx.serialization.json.JsonArray(titles.map(::JsonPrimitive)))
        }, session.accessToken).toString()

    /** TheTVDB, for Israeli titles: the server holds its key. */
    suspend fun tvdbTitle(session: NachosSession, title: String, language: String): String =
        post("/functions/v1/nachos", buildJsonObject { put("action", "tvdb_title"); put("title", title); put("language", language) }, session.accessToken).toString()

    suspend fun tvdbSearch(session: NachosSession, query: String): String =
        post("/functions/v1/nachos", buildJsonObject { put("action", "tvdb_search"); put("query", query) }, session.accessToken).toString()

    suspend fun my(session: NachosSession, profileId: Int, language: String): String =
        post("/functions/v1/nachos", buildJsonObject { put("action", "my"); put("profile", profileId); put("language", language) }, session.accessToken).toString()

    /** Titles the account knows a Hebrew-dubbed copy of. */
    suspend fun dubbedList(session: NachosSession): Set<String> =
        (rpc(session, "nachos_dubbed_list", buildJsonObject { }) as? kotlinx.serialization.json.JsonArray).orEmpty()
            .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.toSet()

    suspend fun dubbedMark(session: NachosSession, item: String, available: Boolean) {
        rpc(session, "nachos_dubbed_mark", buildJsonObject { put("p_item", item); put("p_available", available) })
    }

    /** Throws when the owner doesn't let this person download (or this device isn't theirs any more). */
    suspend fun downloadAllowed(session: NachosSession, deviceId: String) {
        rpc(session, "nachos_download_allowed", buildJsonObject { put("p_device_id", deviceId) })
    }

    suspend fun reportError(session: NachosSession, deviceId: String, code: String, message: String) {
        runCatching {
            rpc(session, "nachos_report_error", buildJsonObject {
                put("p_device_id", deviceId)
                put("p_code", code.take(64))
                put("p_message", message.take(500))
            })
        }
    }

    private suspend fun rpc(session: NachosSession, name: String, args: JsonObject): JsonElement =
        post("/rest/v1/rpc/$name", args, session.accessToken)

    private fun session(result: JsonObject, accessKey: String, refreshKey: String, expiresKey: String, userId: String, userName: String): NachosSession {
        val access = result.string(accessKey) ?: throw NachosAccountException(NachosAccountException.Reason.FAILED, "no token")
        val refresh = result.string(refreshKey) ?: throw NachosAccountException(NachosAccountException.Reason.FAILED, "no token")
        val expiresIn = (result[expiresKey] as? JsonPrimitive)?.longOrNull ?: 3600L
        return NachosSession(
            userId = userId.ifEmpty { (result["user"] as? JsonObject)?.string("id").orEmpty() },
            userName = userName,
            accessToken = access,
            refreshToken = refresh,
            expiresAt = System.currentTimeMillis() + expiresIn * 1000L
        )
    }

    private suspend fun post(path: String, body: JsonObject, token: String?): JsonElement = withContext(Dispatchers.IO) {
        if (!isConfigured) throw NachosAccountException(NachosAccountException.Reason.NOT_CONFIGURED)
        val request = Request.Builder()
            .url(baseUrl + path)
            .header("apikey", key)
            .header("Accept", "application/json")
            .apply { if (token != null) header("Authorization", "Bearer $token") }
            .post(json.encodeToString(JsonElement.serializer(), body).toRequestBody(JSON_TYPE))
            .build()
        val response = try {
            http.newCall(request).execute()
        } catch (error: CancellationException) {
            throw error
        } catch (_: IOException) {
            throw NachosAccountException(NachosAccountException.Reason.UNREACHABLE)
        }
        response.use {
            val text = it.body?.string().orEmpty()
            val parsed = runCatching { if (text.isBlank()) JsonNull else json.parseToJsonElement(text) }.getOrDefault(JsonNull)
            if (it.code in 200..299) return@withContext parsed
            throw errorFor(it.code, parsed as? JsonObject)
        }
    }

    /** Turns any backend error body into a reason. Never includes tokens or passwords. */
    private fun errorFor(status: Int, body: JsonObject?): NachosAccountException {
        val code = body?.string("error") ?: body?.string("error_code")
        val message = body?.string("message") ?: body?.string("msg") ?: body?.string("error_description")
        val reason = NachosAccountException.Reason.fromCode(code)
            ?: NachosAccountException.Reason.fromCode(message)
            ?: when {
                message?.contains("banned", ignoreCase = true) == true -> NachosAccountException.Reason.DISABLED
                status == 401 -> NachosAccountException.Reason.SESSION_ENDED
                status == 429 -> NachosAccountException.Reason.TOO_MANY_ATTEMPTS
                status >= 500 -> NachosAccountException.Reason.UNREACHABLE
                else -> NachosAccountException.Reason.FAILED
            }
        return NachosAccountException(reason, "HTTP $status ${code ?: ""}".trim(), code ?: message?.takeIf { it.length <= 40 })
    }

    private companion object {
        val JSON_TYPE = "application/json".toMediaType()
    }
}

private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
