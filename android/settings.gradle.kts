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
rootProject.name = "field-visit-tracker"
include(":engine")
include(":sim")
// :app is added in wave 2 (Android application module)
if (file("app/build.gradle.kts").exists()) include(":app")
