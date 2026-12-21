plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.aiplayer.companion"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.aiplayer.companion"
        minSdk = 26
        targetSdk = 35
        versionCode = 6
        versionName = "0.6.0-v41"
        // Phones are arm64: dropping the 32-bit and x86 copies of the ONNX native libraries makes the APK much smaller.
        ndk { abiFilters.add("arm64-v8a") }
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
}

// GrokGameModule.kt belongs to the cloud/automation prototype. Its framework
// (BoardDetector and the cloud Agent API) has not been ported to this Android
// app yet. Exclude it from Kotlin compilation without deleting its source.
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    exclude("**/GrokGameModule.kt")
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.20.0")
    implementation("androidx.work:work-runtime:2.9.1")
    debugImplementation("androidx.compose.ui:ui-tooling")
}
