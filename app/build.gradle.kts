import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "ca.silljer.lbzbalance"
    compileSdk = 34

    defaultConfig {
        applicationId = "ca.silljer.lbzbalance"
        minSdk = 25 // many K2001N head units really run Android 7.1, whatever their settings screen says
        targetSdk = 34
        val run = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionCode = run
        versionName = "1.0.$run"
    }

    signingConfigs {
        // The build workflow keeps one key and names it here. Without that, Android Studio's own debug key is used.
        getByName("debug") { System.getenv("LBZ_KEYSTORE")?.let { storeFile = file(it) } }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        checkOnly += "NewApi" // calls that would crash on minSdk
        abortOnError = true
    }
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
