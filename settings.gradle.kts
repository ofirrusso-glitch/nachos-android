pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "0.10.0"
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io")
    }
}

rootProject.name = "Nachos"
include(":app")
include(":baselineprofile")
// Nachos: the app uses the prebuilt decoder in app/libs. The native source module is only needed
// when rebuilding that decoder, so it is left out unless USE_LOCAL_FFMPEG_DECODER=true.
val useLocalFfmpegDecoder = run {
    val local = java.util.Properties()
    val file = file("local.properties")
    if (file.exists()) file.inputStream().use(local::load)
    val value = providers.gradleProperty("useLocalFfmpegDecoder").orNull
        ?: System.getenv("USE_LOCAL_FFMPEG_DECODER")
        ?: local.getProperty("USE_LOCAL_FFMPEG_DECODER")
    value?.trim()?.lowercase() in setOf("1", "true", "yes", "on")
}
if (useLocalFfmpegDecoder) include(":ffmpeg-decoder-downmix")
include(":vpn-core")
include(":vpn-android")

// Full TV build. Keep the external media engine behind a single inclusion point.
apply(from = "optional-videos/select.settings.gradle.kts")
