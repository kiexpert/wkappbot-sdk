plugins {
    id("com.android.application") version "8.5.2" apply false
    id("org.jetbrains.kotlin.android") version "2.0.20" apply false
    id("org.jetbrains.kotlin.jvm") version "2.0.20" apply false
    // Kotlin 2.0 moved the Compose compiler out of the Kotlin plugin into its own, Kotlin-version-
    // matched plugin -- required for any module with buildFeatures.compose = true (see app/build.gradle.kts).
    id("org.jetbrains.kotlin.plugin.compose") version "2.0.20" apply false
}
