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

rootProject.name = "WakeMeUp"
include(":wear")    // Wear OS watch app (does the sleep detection)
include(":mobile")  // Phone companion app
include(":shared")  // Settings model + Data Layer contract used by both
