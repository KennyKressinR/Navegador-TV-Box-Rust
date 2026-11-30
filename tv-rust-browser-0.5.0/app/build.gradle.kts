plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.tvbrowser.rusttv"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.tvbrowser.rusttv"
        minSdk = 23
        targetSdk = 28
        ndk { abiFilters += listOf("armeabi-v7a", "arm64-v8a") }
        versionCode = 5
        versionName = "0.5.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.webkit:webkit:1.12.1")
}
