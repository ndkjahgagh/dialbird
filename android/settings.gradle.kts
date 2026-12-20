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

rootProject.name = "Dialbird"
include(":app")
include(":core-model")
include(":core-player-api")
include(":core-data")
include(":core-vm")
include(":shared-ui")
include(":dvr-agent")
include(":app-desktop")
