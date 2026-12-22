package com.nuvio.tv.nachos

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import com.nuvio.tv.LocaleCache
import java.util.Locale

/**
 * The application's own text, in the language chosen in the app. Screens already follow it, but
 * messages made outside a screen (view models, services, notifications) asked the application for
 * text and got the TV's language, so a Hebrew screen could show an English message.
 */
class NachosAppResources {
    private class Kept(val language: String, val settings: Int, val words: Resources)

    @Volatile private var kept: Kept? = null

    fun of(base: Context, device: Resources): Resources {
        val language = LocaleCache.localeTag
        if (language.isEmpty() || language == LocaleCache.UNSET) return device
        val settings = device.configuration.hashCode()
        kept?.takeIf { it.language == language && it.settings == settings }?.let { return it.words }
        val config = Configuration(device.configuration).apply { setLocale(Locale.forLanguageTag(language)) }
        return base.createConfigurationContext(config).resources.also { kept = Kept(language, settings, it) }
    }
}
