package com.nuvio.tv.nachos

import org.json.JSONArray
import org.json.JSONObject

/**
 * The marks of one profile as this TV keeps them: { "movie:tmdb:603": { "s": 2, "t": when, "a": set by
 * watching, "d": not sent yet } }. "s" 0 is a mark that was taken off.
 */
object NachosTasteRules {
    const val AT_ONCE = 200

    fun mark(signal: Int?, at: Long, auto: Boolean): JSONObject =
        JSONObject().put("s", signal ?: 0).put("t", at).put("a", auto).put("d", true)

    /**
     * What to send. The [first] time also the marks an older version left here: as if they came from
     * watching, so they never replace what the person marked or took off on another device since.
     */
    fun unsent(data: JSONObject, first: Boolean): JSONArray {
        val list = JSONArray()
        for (key in data.keys()) {
            if (list.length() >= AT_ONCE) break
            val m = data.optJSONObject(key) ?: continue
            val old = first && !m.has("d")
            if (!m.optBoolean("d") && !old) continue
            list.put(JSONObject().put("item", key).put("signal", m.optInt("s")).put("at", m.optLong("t"))
                .put("auto", old || m.optBoolean("a")).put("source", "nachos"))
        }
        return list
    }

    /** [data] after a round: what was [sent] is known there, and what came back is the shared truth. */
    fun join(data: JSONObject, sent: JSONArray, received: JSONArray): JSONObject {
        for (i in 0 until sent.length()) {
            val s = sent.getJSONObject(i)
            val m = data.optJSONObject(s.getString("item")) ?: continue
            if (m.optLong("t") == s.getLong("at")) m.put("d", false)
        }
        for (i in 0 until received.length()) {
            val r = received.optJSONObject(i) ?: continue
            val key = r.optString("item")
            val at = r.optLong("at")
            val mine = data.optJSONObject(key)
            // Marked again here in the meantime: that goes with the next round.
            if (mine != null && mine.optBoolean("d") && mine.optLong("t") > at) continue
            data.put(key, JSONObject().put("s", r.optInt("signal")).put("t", at).put("a", r.optBoolean("auto")).put("d", false))
        }
        return data
    }
}

/** What the sign-in screen does with its code when asking about it failed. */
object NachosLinkRules {
    enum class Next { KEEP, NEW_CODE, NEW_CODE_AND_SAY }

    fun after(failure: Throwable): Next {
        val problem = failure as? NachosAccountException ?: return Next.KEEP
        return when (problem.code) {
            // The backend no longer knows this code (it used to stay on the screen until its time was up).
            "code_expired", "bad_code", "code_used" -> Next.NEW_CODE
            else -> when (problem.reason) {
                // Approved on the phone, but this TV can't come in: said here, with a code for next time.
                NachosAccountException.Reason.DEVICE_LIMIT, NachosAccountException.Reason.DEVICE_REVOKED,
                NachosAccountException.Reason.DISABLED, NachosAccountException.Reason.EXPIRED,
                NachosAccountException.Reason.NO_ACCOUNT -> Next.NEW_CODE_AND_SAY
                // No connection, or the server is busy: the code is still good.
                else -> Next.KEEP
            }
        }
    }
}
