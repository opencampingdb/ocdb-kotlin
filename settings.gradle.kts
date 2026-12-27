pluginManagement {
    repositories {
        google()
        // A mirror on Google Cloud. Maven Central limits how much one address may download (429), which fails CI.
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        google()
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
    }
}

rootProject.name = "ocdb-kotlin"
include(":places", ":feedback", ":examples:nearby")
