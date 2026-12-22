package com.nuvio.tv.nachos

import android.content.Context
import com.nuvio.tv.R

/**
 * An error as people read it. Many errors come from the system, a server or the player, in English
 * whatever the app's language is. In Hebrew those become a plain Hebrew sentence that says what kind
 * of problem it is; a short code stays beside it, so the owner can still be told which one it was.
 * Errors that are already in Hebrew, and every error while the app is in English, stay as they are.
 */
object NachosErrors {
    enum class Kind { OFFLINE, SLOW, REFUSED, GONE, SERVER, FORMAT, OTHER }

    fun kindOf(raw: String): Kind {
        val code = HTTP.find(raw)?.groupValues?.get(1)?.toIntOrNull()
        fun has(vararg words: String) = words.any { raw.contains(it, ignoreCase = true) }
        return when {
            code == 401 || code == 403 -> Kind.REFUSED
            code == 404 || code == 410 -> Kind.GONE
            code != null && code >= 500 -> Kind.SERVER
            has("timeout", "timed out") -> Kind.SLOW
            has("Unable to resolve host", "UnknownHost", "Failed to connect", "NETWORK_CONNECTION_FAILED", "unreachable", "Connection reset", "Connection refused") -> Kind.OFFLINE
            has("DECODER", "DECODING", "PARSING", "UnrecognizedInputFormat") -> Kind.FORMAT
            else -> Kind.OTHER
        }
    }

    /** The short code to keep: "HTTP 403", "ERROR_CODE_IO_UNSPECIFIED". */
    fun codeOf(raw: String): String? = HTTP.find(raw)?.value?.uppercase() ?: PLAYER.find(raw)?.value

    fun text(context: Context, raw: String?, playing: Boolean = false): String {
        val whole = raw?.trim().orEmpty()
        if (whole.isNotEmpty() && (nachosAppLanguage() != "he" || isHebrew(whole))) return whole
        // A hint that the app itself added below, in Hebrew, stays.
        val (hints, foreign) = whole.split("\n\n").partition { isHebrew(it) }
        val message = foreign.joinToString(" ")
        val words = nachosLocalized(context).getString(
            when (kindOf(message)) {
                Kind.OFFLINE -> R.string.nachos_error_offline
                Kind.SLOW -> R.string.nachos_error_slow
                Kind.REFUSED -> R.string.nachos_error_refused
                Kind.GONE -> R.string.nachos_error_gone
                Kind.SERVER -> R.string.nachos_error_server
                Kind.FORMAT -> R.string.nachos_error_format
                Kind.OTHER -> if (playing) R.string.nachos_error_playback else R.string.nachos_error_other
            }
        )
        // (Marked as left to right, or the code would be read backwards inside the Hebrew.)
        val first = codeOf(message)?.let { "$words\n\u2066$it\u2069" } ?: words
        return (listOf(first) + hints).joinToString("\n\n")
    }

    /** Hebrew at its start, whatever comes after it (a code, a server's name). */
    fun isHebrew(text: String): Boolean = text.firstOrNull { it.isLetter() }?.let { it in '\u05d0'..'\u05ea' } == true ||
        text.count { it in '\u05d0'..'\u05ea' } > text.count { it in 'a'..'z' }

    private val HTTP = Regex("HTTP[ :]*(\\d{3})", RegexOption.IGNORE_CASE)
    private val PLAYER = Regex("ERROR_CODE_[A-Z_]+")
}
