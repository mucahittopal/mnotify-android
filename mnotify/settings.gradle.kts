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
        // Yalnızca kendi kablosuz hata ayıklamamıza bağlanan adb kütüphanesi
        // ve onun SPAKE2 parçası; başka hiçbir şey buradan çekilmesin.
        maven("https://jitpack.io") {
            content {
                includeModule("com.github.MuntashirAkon", "libadb-android")
                includeGroup("com.github.MuntashirAkon.spake2-java")
            }
        }
    }
}
rootProject.name = "MNotify"
include(":app")
