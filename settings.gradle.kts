pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}
// build-logic provides HrGate to watch/build.gradle.kts via the buildscript classpath.
includeBuild("build-logic")
rootProject.name = "wger-wear"
include(":core", ":watch")
