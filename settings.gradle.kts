pluginManagement {
    includeBuild("native-load-gradle-plugin")
    repositories {
        gradlePluginPortal()
        google()
        mavenCentral()
        maven("https://plugins.gradle.org/m2/")
    }
}
includeBuild("parser")
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io")
        maven("https://plugins.gradle.org/m2/")
    }
}
rootProject.name = "Kodo TV"
include(":app:smartphone")
include(":core", ":core:foundation")
include(
    ":extension:api",
    ":extension:runtime",
    ":extension:transport-android",
    ":extension:sdk-android",
)
include(":data")
include(
    ":business:foryou",
    ":business:favorite",
    ":business:setting",
    ":business:playlist",
    ":business:playlist-configuration",
    ":business:channel",
)
include(":baselineprofile:smartphone")
include(":i18n")
include(
    ":lint:annotation",
    ":lint:processor"
)
