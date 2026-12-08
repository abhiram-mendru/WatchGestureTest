plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Optional: Samsung Health Sensor SDK for raw PPG in recording mode.
// Put samsung-health-sensor-api-<version>.aar in wear/libs/ and sync Gradle; without it the
// project still builds and records motion sensors only. See README > Recording mode.
val samsungHealthAar: File? = file("libs").listFiles()
    ?.firstOrNull { it.name.startsWith("samsung-health-sensor") && it.extension == "aar" }

android {
    namespace = "com.abroom.gesturetest.wear"
    compileSdk = 35

    defaultConfig {
        // Must match the phone app's applicationId so Data Layer messages are delivered.
        applicationId = "com.abroom.gesturetest"
        minSdk = 30
        targetSdk = 35
        versionCode = 1
        versionName = "0.1"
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
    buildFeatures {
        compose = true
    }
    sourceSets {
        getByName("main") {
            // Real PPG code only when the SDK is present; otherwise a stub.
            java.srcDir(if (samsungHealthAar != null) "src/ppg/java" else "src/noppg/java")
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")

    implementation("androidx.wear.compose:compose-material:1.4.1")
    implementation("androidx.wear.compose:compose-foundation:1.4.1")
    implementation("androidx.wear:wear:1.3.0")   // AmbientLifecycleObserver (dim always-on screen)

    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")

    implementation("com.google.android.gms:play-services-wearable:19.0.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.9.0")

    if (samsungHealthAar != null) implementation(files(samsungHealthAar))
}
