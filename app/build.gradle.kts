plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.rishaan.jarvis"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.rishaan.jarvis"
        minSdk = 26          // Android 8.0 and newer
        targetSdk = 34
        versionCode = 1
        versionName = "1.0-stage1"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

// No third-party libraries: only the Android framework and the Kotlin standard library.
