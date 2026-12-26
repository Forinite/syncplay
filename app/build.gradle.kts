plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.syncplay"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.syncplay"
        minSdk = 26
        targetSdk = 34
        versionCode = 3
        versionName = "2.1"
    }

    // Always sign with the same key (app/debug.keystore) so new builds install
    // over the old app instead of requiring an uninstall first.
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

// Built APKs are named echo-<version>-<buildType>.apk (e.g. echo-2.1-debug.apk)
// instead of app-debug.apk, so downloaded builds are easy to tell apart.
base.archivesName.set("echo-${android.defaultConfig.versionName}")

// No libraries needed: everything uses the Android framework.
