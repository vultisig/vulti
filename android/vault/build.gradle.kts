plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.vulti.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.vulti.app"
        // 31: hardware keystore ECDH, BiometricPrompt with device credential,
        // and dataExtractionRules (device-transfer exclusion).
        minSdk = 31
        targetSdk = 36
        versionCode = 1
        versionName = "0.1"
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    sourceSets {
        getByName("main") {
            // Generated bindings and cross-compiled core, from scripts/build-bindings.sh
            // and scripts/build-android.sh.
            kotlin.srcDir("../../bindings/kotlin")
            jniLibs.srcDir("../../bindings/android/jniLibs")
        }
    }
}

dependencies {
    implementation("net.java.dev.jna:jna:5.17.0@aar")
    implementation("androidx.biometric:biometric:1.1.0")
    // biometric 1.1.0 pulls an old fragment/activity without the result API.
    implementation("androidx.activity:activity:1.12.4")
    implementation("androidx.fragment:fragment:1.8.5")
    implementation("androidx.camera:camera-camera2:1.4.2")
    implementation("androidx.camera:camera-lifecycle:1.4.2")
    implementation("androidx.camera:camera-view:1.4.2")
    implementation("com.google.zxing:core:3.5.3")
    // Passkey provider (Credential Manager). Not credentials-play-services-auth: no Play services.
    implementation("androidx.credentials:credentials:1.6.0")

    // UI: Jetpack Compose with Material 3.
    implementation(platform("androidx.compose:compose-bom:2026.06.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.activity:activity-compose:1.12.4")
}
