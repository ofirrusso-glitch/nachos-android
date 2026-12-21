package com.nuvio.tv.nachos

import android.content.Context
import com.nuvio.tv.data.remote.supabase.AvatarCatalogItem
import org.json.JSONArray
import org.json.JSONObject

/**
 * Nachos profile pictures. The owner's own set (uploaded in the dashboard to the backend's
 * storage, so it is in neither the APK nor the public repository) when there is one; otherwise
 * an original set that ships inside the app (assets/nachos_avatars).
 */
object NachosAvatars {
    private const val PREFS = "nachos_avatars"
    private const val KEY = "owner_catalog"

    private val names = listOf(
        "smile_1", "smile_2", "smile_3", "smile_4", "cool", "star", "heart",
        "cat", "bear", "panda", "fox", "bunny", "penguin", "owl", "frog",
        "dino", "robot", "alien", "ghost", "monster"
    )

    private val builtIn: List<AvatarCatalogItem> = names.mapIndexed { i, name ->
        AvatarCatalogItem(
            id = "nachos_$name",
            displayName = name.replace('_', ' ').replaceFirstChar { it.uppercase() },
            imageUrl = "file:///android_asset/nachos_avatars/$name.png",
            category = if (i < 7) "faces" else "animals",
            sortOrder = i
        )
    }

    @Volatile private var owner: List<AvatarCatalogItem>? = null

    private val mutableChanges = kotlinx.coroutines.flow.MutableStateFlow(0)
    /** Goes up when the owner's pictures change, so open screens load them again. */
    val changes: kotlinx.coroutines.flow.StateFlow<Int> = mutableChanges

    fun catalog(context: Context): List<AvatarCatalogItem> {
        val list = owner ?: read(context).also { owner = it }
        return list.ifEmpty { builtIn }
    }

    /** Saves the owner's pictures (already as public addresses). Returns true when they changed. */
    fun save(context: Context, items: List<AvatarCatalogItem>): Boolean {
        val text = JSONArray(items.map { a ->
            JSONObject().put("id", a.id).put("name", a.displayName).put("url", a.imageUrl)
                .put("category", a.category).put("order", a.sortOrder)
        }).toString()
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getString(KEY, "") == text) return false
        prefs.edit().putString(KEY, text).apply()
        owner = items
        mutableChanges.value = mutableChanges.value + 1
        return true
    }

    private fun read(context: Context): List<AvatarCatalogItem> = runCatching {
        val arr = JSONArray(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, "[]"))
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            AvatarCatalogItem(
                id = o.getString("id"), displayName = o.optString("name"), imageUrl = o.getString("url"),
                category = o.optString("category"), sortOrder = o.optInt("order", i)
            )
        }
    }.getOrDefault(emptyList())
}
