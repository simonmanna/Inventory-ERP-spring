// Root build file — plugin versions only; module config lives in app/build.gradle.kts.
// Toolchain: Gradle 9.9 + AGP 9.5 (built-in Kotlin) + Kotlin 2.4 (Hilt metadata limit), daemon on JDK 25.
plugins {
    id("com.android.application") version "9.5.3" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21" apply false
    id("com.google.devtools.ksp") version "2.3.16" apply false
    id("com.google.dagger.hilt.android") version "2.61" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "2.4.21" apply false
}
