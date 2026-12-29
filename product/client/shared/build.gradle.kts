plugins {
    kotlin("multiplatform")
}

if (providers.gradleProperty("android").isPresent) {
    apply(from = "android.gradle.kts")
}

kotlin {
    jvmToolchain(21)
    jvm {
        compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
    sourceSets {
        commonTest.dependencies { implementation(kotlin("test")) }
    }
}
