plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.blud.cloner"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.blud.cloner"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }

    // The workflow keeps one key in the repo so new builds install over old ones.
    signingConfigs {
        getByName("debug") {
            val key = rootProject.file("../debug.keystore")
            if (key.exists()) {
                storeFile = key
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("com.android.tools.build:apksig:8.7.3")
}
