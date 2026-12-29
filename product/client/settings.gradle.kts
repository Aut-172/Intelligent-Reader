pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
        if (providers.gradleProperty("android").isPresent) google()
    }
    plugins {
        kotlin("multiplatform") version "2.1.20"
        kotlin("jvm") version "2.1.20"
        kotlin("android") version "2.1.20"
        id("com.android.library") version "8.7.3"
        id("com.android.application") version "8.7.3"
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
        if (providers.gradleProperty("android").isPresent) google()
    }
}

rootProject.name = "intelligent-reader-client"
include(":shared", ":windowsApp")
if (providers.gradleProperty("android").isPresent) {
    include(":androidApp")
    project(":shared").buildFileName = "android.gradle.kts"
}
