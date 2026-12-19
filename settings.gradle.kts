pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral()
        google()
        // QVAC's Android SDK ships as a Maven repo ZIP. Run scripts/fetch-qvac.sh to populate it.
        maven { url = uri(file("third_party/qvac-maven")) }
        exclusiveContent {
            forRepository { maven { url = uri("https://jitpack.io") } }
            filter { includeGroupByRegex("com\\.github\\.holepunchto.*") }
        }
    }
}
rootProject.name = "Dandroid"
include(":app")
