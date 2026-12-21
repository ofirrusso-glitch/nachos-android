package com.nuvio.tv.nachos

import android.content.Context

/** Nachos: the profile this TV opens with, without asking "Who's watching?" (none: always ask). */
object NachosDefaultProfile {
    private const val FILE = "nachos_profiles"
    private const val KEY = "default_profile"

    fun get(context: Context): Int? =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getInt(KEY, -1).takeIf { it > 0 }

    fun set(context: Context, id: Int?) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().apply {
            if (id == null) remove(KEY) else putInt(KEY, id)
        }.apply()
    }
}
