pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral()
        google()
        // Run :app:prepareQvac separately, before Gradle resolves app dependencies.
        exclusiveContent {
            forRepository { maven { url = uri(file("third_party/qvac-maven")) } }
            filter { includeGroup("io.tether") }
        }
        exclusiveContent {
            forRepository { maven { url = uri("https://jitpack.io") } }
            filter { includeGroupByRegex("com\\.github\\.holepunchto.*") }
        }
    }
}
rootProject.name = "Dandroid"
include(":app")
