plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.spindle.rooms"
    compileSdk = 35
    defaultConfig {
        applicationId = "dev.spindle.rooms"
        minSdk = 26
        targetSdk = 35
        versionCode = 44
        versionName = "0.44"
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    testOptions { unitTests.isIncludeAndroidResources = true }
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    testImplementation("junit:junit:4.13.2")
    testImplementation("androidx.test:core:1.6.1")
    testImplementation("org.robolectric:robolectric:4.18.1")
}

// Maven Central rate-limited the newest native graphics runtime; pin the previous one for preview rendering.
configurations.all { resolutionStrategy.force("org.robolectric:nativeruntime-dist-compat:1.0.17") }
