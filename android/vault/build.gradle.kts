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
        // The code's package (namespace) stays com.vulti.app.
        applicationId = "org.vulti.app"
        // 31: hardware keystore ECDH, BiometricPrompt with device credential,
        // and dataExtractionRules (device-transfer exclusion).
        minSdk = 31
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        targetSdk = 36
        versionCode = 6
        versionName = "26.6"
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        // A browser that Fill trusts in this build only, beside the listed ones:
        // empty here, so release and profile builds serve the listed browsers alone.
        buildConfigField("String", "TEST_BROWSER", "\"\"")
        buildConfigField("String", "TEST_BROWSER_CERT", "\"\"")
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
        // Debug builds also fill in Chromium (org.chromium.chrome, signed with the
        // Android test key, as Google's snapshot builds are): the flows harness drives
        // it on an emulator against the fake sites (flows/README.md "Android Chrome").
        debug {
            buildConfigField("String", "TEST_BROWSER", "\"org.chromium.chrome\"")
            buildConfigField("String", "TEST_BROWSER_CERT",
                "\"32:A2:FC:74:D7:31:10:58:59:E5:A8:5D:F1:6D:95:F1:02:D8:5B:22:09:9B:80:64:C5:D8:91:5C:61:DA:D1:E0\"")
        }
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

    packaging { resources { excludes += "/README.md" } }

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
            // What the watch app (:watch) has too: the keystore and the Bluetooth link.
            kotlin.srcDir("../shared")
            jniLibs.srcDir("../../bindings/android/jniLibs")
            // The languages (engine/Words.kt).
            resources.srcDir("../../i18n")
        }
        // Where the core (Rust) has taken over from Kotlin (engine/SitesBefore.kt, ListBefore.kt): a debug build has it, the
        // others keep the Kotlin. -Pvulti.rust=on or off sets it for all.
        for ((type, usual) in listOf("debug" to "on", "release" to "off", "profile" to "off")) {
            getByName(type).kotlin.srcDir("src/rust/" + (findProperty("vulti.rust") ?: usual))
        }
    }
}

// The unit tests run the core too, as the desktop's do: the debug build of `cargo build -p vulti-ffi`.
tasks.withType<Test>().configureEach {
    systemProperty("jna.library.path", rootDir.resolve("../target/debug").canonicalPath)
}

// ONNX Runtime, built by scripts/build-onnxruntime.sh (bindings/ is ignored by git).
val onnxRuntimeAar: File = rootProject.file("../bindings/android/onnxruntime-android-1.32.0-ocr.aar")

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
    // run by ONNX Runtime on the device (MIT). Our own build with only the
    // models' operators (scripts/build-onnxruntime.sh): about 3 MB per ABI,
    // not the Maven package's 36 MB. No network, no metrics.
    implementation(files(onnxRuntimeAar))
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
    // The library for this computer; the one above has Android's only.
    testRuntimeOnly("net.java.dev.jna:jna:5.17.0@jar")
    // On-device tests (src/androidTest): PaddleOcr through the ONNX Runtime build.
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("junit:junit:4.13.2")
}

// The native libraries come from outside the build (bindings/android/jniLibs, which git
// ignores), so a checkout without them would make an app that quietly lacks a transport:
// without libtailcat it can only reach other devices on the same local network, and a
// phone on cellular data, or on Wi-Fi that keeps devices apart (a plane's, a hotel's),
// can never connect. Refuse to build it instead.
val checkNativeLibs by tasks.registering {
    val dir = rootProject.file("../bindings/android/jniLibs/arm64-v8a")
    doLast {
        // libvulti_net (iroh) as well: since 2026-12-17 every device runs it beside
        // tailcat, and a phone without it has one way fewer off the local network.
        val missing = listOf("libvulti_ffi.so", "libtailcat.so", "libvulti_net.so").filter { !File(dir, it).isFile }
        if (missing.isNotEmpty()) throw GradleException(
            "Missing ${missing.joinToString()} in $dir: run scripts/build-android.sh" +
                (if ("libtailcat.so" in missing) " and scripts/build-tailcat.sh android" else "") +
                (if ("libvulti_net.so" in missing) " and scripts/build-vulti-net.sh android" else "") + " first.")
        // Without it Scan card and Scan ID would not compile, so say what to run.
        if (!onnxRuntimeAar.isFile) throw GradleException(
            "Missing $onnxRuntimeAar: run scripts/build-onnxruntime.sh first.")
    }
}
tasks.named("preBuild") { dependsOn(checkNativeLibs) }
