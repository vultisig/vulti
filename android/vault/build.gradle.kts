import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.vulti.app"
    compileSdk = 36
    // Named so the release build can strip the native libraries.
    ndkVersion = "29.0.14206865"

    defaultConfig {
        applicationId = "com.vulti.app"
        // 31: hardware keystore ECDH, BiometricPrompt with device credential,
        // and dataExtractionRules (device-transfer exclusion).
        minSdk = 31
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }

    // The upload key is not in git: android/keystore.properties (ignored) or
    // the VULTI_UPLOAD_* environment variables name it. Without either, the
    // release build is left unsigned. See android/README.md.
    signingConfigs {
        create("release") {
            val p = Properties()
            rootProject.file("keystore.properties").takeIf { it.isFile }?.inputStream()?.use { p.load(it) }
            fun v(key: String, env: String): String? = p.getProperty(key) ?: System.getenv(env)
            v("storeFile", "VULTI_UPLOAD_STORE_FILE")?.let { storeFile = rootProject.file(it) }
            storePassword = v("storePassword", "VULTI_UPLOAD_STORE_PASSWORD")
            keyAlias = v("keyAlias", "VULTI_UPLOAD_KEY_ALIAS")
            keyPassword = v("keyPassword", "VULTI_UPLOAD_KEY_PASSWORD")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfigs.getByName("release").takeIf { it.storeFile != null }?.let { signingConfig = it }
            // Symbol tables for the native core, so Play can read native crashes.
            ndk { debugSymbolLevel = "SYMBOL_TABLE" }
        }
        // The release build (R8, not debuggable: Compose runs several times faster than in
        // debug) signed with the debug key, for test phones: it installs over the debug
        // build without an uninstall, so the phone's keystore keys and vault stay.
        create("profile") {
            initWith(getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
        }
    }

    lint {
        lintConfig = file("lint.xml")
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
    // Scan card and Scan ID: PaddleOCR's PP-OCRv3 English models (assets/ocr)
    // run by ONNX Runtime on the device (MIT). No network, no metrics.
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")
    // Passkey provider (Credential Manager). Not credentials-play-services-auth: no Play services.
    implementation("androidx.credentials:credentials:1.6.0")

    // UI: Jetpack Compose with Material 3.
    implementation(platform("androidx.compose:compose-bom:2026.06.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.activity:activity-compose:1.12.4")

    // JVM unit tests of pure code (src/test).
    testImplementation("junit:junit:4.13.2")
}

// The native libraries come from outside the build (bindings/android/jniLibs, which git
// ignores), so a checkout without them would make an app that quietly lacks a transport:
// without libtailcat it can only reach other devices on the same local network, and a
// phone on cellular data, or on Wi-Fi that keeps devices apart (a plane's, a hotel's),
// can never connect. Refuse to build it instead.
val checkNativeLibs by tasks.registering {
    val dir = rootProject.file("../bindings/android/jniLibs/arm64-v8a")
    doLast {
        val missing = listOf("libvulti_ffi.so", "libtailcat.so").filter { !File(dir, it).isFile }
        if (missing.isNotEmpty()) throw GradleException(
            "Missing ${missing.joinToString()} in $dir: run scripts/build-android.sh" +
                (if ("libtailcat.so" in missing) " and scripts/build-tailcat.sh android" else "") + " first.")
        // On trial: an app without it works over tailcat alone and shows no "On trial" section.
        if (!File(dir, "libvulti_net.so").isFile) logger.warn(
            "No libvulti_net.so in $dir: this build has no iroh (scripts/build-vulti-net.sh android).")
    }
}
tasks.named("preBuild") { dependsOn(checkNativeLibs) }
