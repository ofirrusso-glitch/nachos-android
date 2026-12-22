package com.nuvio.tv.nachos

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * May this account download? The owner sets it for each person in the dashboard. The last answer is kept
 * for when there is no connection, and only decides what is shown and what already saved can be played:
 * before anything new is downloaded the backend itself is asked, and without its yes nothing starts.
 */
object NachosDownloads {
    private const val FILE = "nachos_permissions"
    private val mutableAllowed = MutableStateFlow(true)
    val allowed: StateFlow<Boolean> = mutableAllowed

    /** Set by the account: asks the backend. False when it refused or couldn't be reached. */
    @Volatile internal var ask: (suspend () -> Boolean)? = null

    fun load(context: Context) {
        mutableAllowed.value = prefs(context).getBoolean("downloads", true)
    }

    fun set(context: Context, allowed: Boolean) {
        if (mutableAllowed.value == allowed) return
        prefs(context).edit().putBoolean("downloads", allowed).apply()
        mutableAllowed.value = allowed
    }

    suspend fun mayStart(): Boolean = allowed.value && ask?.invoke() == true

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
}
