package com.nuvio.tv.nachos

import com.nuvio.tv.core.profile.ProfileManager
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

/** The app's language for movie data: "he" (Hebrew) unless the app is set to English. */
fun nachosAppLanguage(): String {
    val tag = com.nuvio.tv.LocaleCache.localeTag.takeIf { it != com.nuvio.tv.LocaleCache.UNSET }
        ?: java.util.Locale.getDefault().language
    return if (tag.startsWith("en", ignoreCase = true)) "en" else "he"
}

/**
 * Resources in the app's own language. The application context keeps the device's language, so
 * text made outside a screen (Home's own rows, collection names) would otherwise come out in English.
 */
fun nachosLocalized(context: android.content.Context): android.content.Context {
    val locale = if (nachosAppLanguage() == "he") java.util.Locale("iw") else java.util.Locale.ENGLISH
    val config = android.content.res.Configuration(context.resources.configuration)
    config.setLocale(locale)
    return context.createConfigurationContext(config)
}

/**
 * Nachos kids profiles: while one is active, Home shows only children's rows, Live TV is hidden,
 * and a title opens only when its age rating is one for children. A title without a known rating
 * stays closed (it's safer to ask an adult than to guess).
 */
@Singleton
class NachosKids @Inject constructor(profileManager: ProfileManager) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val active: StateFlow<Boolean> = combine(profileManager.profiles, profileManager.activeProfileId) { profiles, id ->
        profiles.firstOrNull { it.id == id }?.isKids == true
    }.stateIn(scope, SharingStarted.Eagerly, profileManager.activeProfile?.isKids == true)

    companion object {
        /** US, UK, Israeli and international ratings meant for children (up to "PG" / "7"). */
        private val KIDS_RATINGS = setOf(
            "G", "PG", "TV-Y", "TV-Y7", "TV-Y7-FV", "TV-G", "TV-PG", "U", "UC", "ALL", "0", "3", "6", "7",
            "E", "C", "C8", "L", "AL", "TP", "FSK 0", "FSK 6", "PG-8", "8"
        )

        fun allows(ageRating: String?): Boolean {
            val r = ageRating?.trim()?.uppercase()?.removePrefix("RATED ")?.takeIf { it.isNotEmpty() } ?: return false
            return r in KIDS_RATINGS || r.removeSuffix("+") in KIDS_RATINGS
        }
    }
}

@EntryPoint
@InstallIn(SingletonComponent::class)
interface NachosKidsEntryPoint {
    fun nachosKids(): NachosKids
    fun nachosHomeCatalog(): NachosHomeCatalog
    fun nachosRecommendations(): NachosRecommendations
    fun nachosCollections(): NachosCollections
}
