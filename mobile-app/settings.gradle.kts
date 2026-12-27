pluginManagement {
    repositories {
        google {
            // Из Google берётся только своё: остальное не должно искаться в двух местах.
            mavenContent {
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        google {
            // Из Google берётся только своё: остальное не должно искаться в двух местах.
            mavenContent {
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }
        }
        mavenCentral()
    }
}

rootProject.name = "ai-hub-mobile"
include(":core") // чистый Kotlin: API, хранилища, TTL
include(":app") // Android: экраны, Keystore, WorkManager
