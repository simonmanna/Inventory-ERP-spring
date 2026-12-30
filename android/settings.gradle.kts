pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // SQLCipher for Android (encrypted Room database).
        maven("https://jitpack.io")
    }
}

rootProject.name = "pos-cafe-android"
include(":app")
// The field operators' app (ADR-S111): its own application, no till code.
include(":field")
// The test app that asks whether a barcode belongs to the item (ADR-S114): no server, no till code.
include(":itemcheck")
