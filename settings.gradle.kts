pluginManagement {
    repositories {
        System.getenv("CRAFTPLAN_MAVEN_CACHE")?.let { maven { url = uri(it) } }
        // The Compose marker is verified from Maven Central (or the existing offline cache).
        google {
            content { excludeModule("org.jetbrains.kotlin.plugin.compose", "org.jetbrains.kotlin.plugin.compose.gradle.plugin") }
        }
        mavenCentral()
        gradlePluginPortal {
            content { excludeModule("org.jetbrains.kotlin.plugin.compose", "org.jetbrains.kotlin.plugin.compose.gradle.plugin") }
        }
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        System.getenv("CRAFTPLAN_MAVEN_CACHE")?.let { maven { url = uri(it) } }
        google()
        mavenCentral()
    }
}

rootProject.name = "CraftPlan"
include(":app")
