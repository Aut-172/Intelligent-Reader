plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "reader.androidapp"
    compileSdk = 35
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "reader.androidapp"
        minSdk = 31
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("boolean", "ENABLE_SYNC_LAB", "false")
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        create("syncLab") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".synclab"
            matchingFallbacks += listOf("debug")
            buildConfigField("boolean", "ENABLE_SYNC_LAB", "true")
        }
    }

    if (providers.gradleProperty("syncLabTest").isPresent) testBuildType = "syncLab"

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

kotlin.sourceSets.named("test") {
    kotlin.srcDir(rootProject.file("test-fixtures/kotlin"))
}

dependencies {
    implementation(project(":shared"))
    implementation("androidx.work:work-runtime:2.10.1")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.6.2")
}
