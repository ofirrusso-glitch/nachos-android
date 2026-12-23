package com.nuvio.tv.nachos

import android.content.Context
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Where a profile stands with a title. The order is the page's. */
enum class NachosStatus(val key: String) { WATCHING("watching"), COMPLETED("completed"), PAUSED("paused"), PLANNED("planned") }

/** One title in its status; [progress] of the episode or the movie it stopped in, 0–1. */
data class NachosStanding(val title: String, val watched: Int, val episodes: Int?, val progress: Float?, val season: Int, val episode: Int)

data class NachosStats(val movies: Int, val shows: Int, val episodes: Int, val hours: Int, val days30: Int)

/** What a profile tends to like; a part there isn't enough behind is empty or null. */
data class NachosTasteProfile(
    /** How many titles this rests on. */
    val titles: Int,
    /** TMDB's genre number and its share, the strongest first. */
    val genres: List<Pair<Int, Float>>,
    /** How much of it is movies, 0–1. */
    val movies: Float?,
    /** 2010 → its share. */
    val decades: List<Pair<Int, Float>>,
    val people: List<Person>,
    val rating: Double?
) {
    data class Person(val name: String, val director: Boolean, val titles: Int)
}

/**
 * "My Nachos" as the backend works it out from the profile's synced history, marks and saved titles
 * (CONTRACT-v30 §5), so that every device says the same about the same person.
 */
data class NachosMyAnswer(val statuses: Map<NachosStatus, List<NachosStanding>>, val stats: NachosStats, val taste: NachosTasteProfile?, val complete: Boolean) {
    companion object {
        fun parse(text: String): NachosMyAnswer? = runCatching {
            val j = JSONObject(text)
            val all = j.getJSONObject("statuses")
            val s = j.getJSONObject("stats")
            NachosMyAnswer(
                NachosStatus.entries.associateWith { status ->
                    list(all.optJSONArray(status.key)).mapNotNull { t ->
                        val title = t.optString("title").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                        NachosStanding(title, t.optInt("watched"), t.optInt("episodes").takeIf { it > 0 }, t.optDouble("progress").takeIf { !it.isNaN() }?.toFloat(), t.optInt("season"), t.optInt("episode"))
                    }
                },
                NachosStats(s.optInt("movies"), s.optInt("shows"), s.optInt("episodes"), s.optInt("hours"), s.optInt("days30")),
                j.optJSONObject("taste")?.let { t ->
                    NachosTasteProfile(
                        titles = t.optInt("titles"),
                        genres = list(t.optJSONArray("genres")).map { it.optInt("id") to it.optDouble("share", 0.0).toFloat() },
                        movies = t.optDouble("movies").takeIf { !it.isNaN() }?.toFloat(),
                        decades = list(t.optJSONArray("decades")).map { it.optInt("from") to it.optDouble("share", 0.0).toFloat() },
                        people = list(t.optJSONArray("people")).map { NachosTasteProfile.Person(it.optString("name"), it.optString("job") == "director", it.optInt("titles")) }.filter { it.name.isNotBlank() },
                        rating = t.optDouble("rating").takeIf { !it.isNaN() }
                    )
                },
                j.optBoolean("complete", true)
            )
        }.getOrNull()

        private fun list(a: JSONArray?): List<JSONObject> = (0 until (a?.length() ?: 0)).mapNotNull { a!!.optJSONObject(it) }
    }
}

@Singleton
class NachosMy @Inject constructor(
    @ApplicationContext private val context: Context,
    private val account: NachosAccountManager,
    private val history: NachosHistorySync
) {
    /** Account and profile: another account's profile 1 is somebody else. */
    private val last = ConcurrentHashMap<Pair<String, Int>, NachosMyAnswer>()

    /** The answer kept from the last time; null when there never was one (an older backend, or no connection yet). */
    suspend fun kept(profileId: Int): NachosMyAnswer? {
        val user = account.signedInUserId() ?: return null
        last[user to profileId]?.let { return it }
        return withContext(Dispatchers.IO) {
            runCatching {
                file(profileId).takeIf { it.exists() }?.let { JSONObject(it.readText()) }?.takeIf { it.optString("user") == user }?.let { NachosMyAnswer.parse(it.getString("answer")) }
            }.getOrNull()
        }?.also { last[user to profileId] = it }
    }

    /** What this TV knows is sent first, then the backend is asked; once more when it was still looking titles up. */
    fun fresh(profileId: Int, language: String): Flow<NachosMyAnswer> = flow {
        val user = account.signedInUserId() ?: return@flow
        history.now(profileId)
        repeat(2) { round ->
            if (round > 0) delay(ONCE_MORE_MS)
            val text = try {
                account.my(profileId, language)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("NachosMy", "Not answered: ${e.javaClass.simpleName}")
                null
            }
            val answer = text?.let(NachosMyAnswer::parse) ?: return@flow
            last[user to profileId] = answer
            runCatching { file(profileId).writeText(JSONObject().put("user", user).put("answer", text).toString()) }
            emit(answer)
            if (answer.complete) return@flow
        }
    }.flowOn(Dispatchers.IO)

    private fun file(profileId: Int) = File(context.filesDir, "nachos_my_$profileId.json")

    private companion object { const val ONCE_MORE_MS = 5_000L }
}
