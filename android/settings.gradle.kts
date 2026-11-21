// BEENest – aplikacja na Androida: cienka ramka (WebView) na panel z ula. Interfejs jest wspólny ze stroną.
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
rootProject.name = "BEENest"
include(":app")
