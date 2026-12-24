pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "PhotoBridge"
include(":server", ":devserver", ":motionphoto")

// El CI de iOS solo necesita el servidor de pruebas y no tiene el SDK de Android.
if (System.getenv("PB_SERVER_ONLY") == null) {
    include(":storage", ":app")
}
