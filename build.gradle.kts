plugins {
    id("com.android.application") version "8.9.1" apply false
    // Kotlin 2.x ships the Compose compiler as its own plugin, version-locked to Kotlin.
    id("org.jetbrains.kotlin.android") version "2.1.20" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.1.20" apply false
}
