import java.util.Properties

// Vulti on a Wear OS watch: a co-signer for its phone's vault, never a vault
// of its own (docs/SPEC.md 6.35). It reaches the phone over Bluetooth, with
// no Google Play services. Sources: this project's, and, compiled in place,
// the engine (:vault), the keystore and link (../shared) and the bindings.
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.vulti.watch"
    compileSdk = 36
    ndkVersion = "29.0.14206865"

    defaultConfig {
        // The phone app's own, so that one Play listing has both.
        applicationId = "org.vulti.app"
        // Wear OS 4 (Android 13).
        minSdk = 33
        targetSdk = 36
        // The build, the same as the phone's (vault/build.gradle.kts), a billion up: Google Play
        // wants the two apart. The home screen shows it without the billion.
        versionCode = 1_000_000_000 + 6
        versionName = "26.6"
        // Many watches run 32-bit apps only.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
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
        }
        // As the phone app's: the release build with the debug key, for test watches.
        create("profile") {
            initWith(getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
        }
    }

    // The engine is the phone app's: so are its exceptions.
    lint { lintConfig = file("../vault/lint.xml") }

    buildFeatures { compose = true; buildConfig = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // The watch never syncs: the phone's two transports stay out of it.
    packaging { resources { excludes += "/README.md" }; jniLibs { excludes += listOf("**/libtailcat.so", "**/libvulti_net.so") } }

    sourceSets {
        getByName("main") {
            kotlin.srcDir("../vault/src/main/java/com/vulti/engine")
            kotlin.srcDir("../shared")
            kotlin.srcDir("../../bindings/kotlin")
            jniLibs.srcDir("../../bindings/android/jniLibs")
            // The languages (engine/Words.kt).
            resources.srcDir("../../i18n")
        }
        // As the phone app's: -Pvulti.rust.
        for ((type, usual) in listOf("debug" to "on", "release" to "off", "profile" to "off")) {
            getByName(type).kotlin.srcDir("../vault/src/rust/" + (findProperty("vulti.rust") ?: usual))
        }
    }
}

dependencies {
    implementation("net.java.dev.jna:jna:5.17.0@aar")
    implementation("androidx.activity:activity-compose:1.12.4")
    implementation(platform("androidx.compose:compose-bom:2026.06.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.ui:ui")
}

// The core comes from outside the build, as in :vault. A 32-bit watch without its own would crash.
val checkNativeLibs by tasks.registering {
    val dir = rootProject.file("../bindings/android/jniLibs")
    doLast {
        val missing = listOf("arm64-v8a", "armeabi-v7a").filter { !File(dir, "$it/libvulti_ffi.so").isFile }
        if (missing.isNotEmpty()) throw GradleException("Missing libvulti_ffi.so for ${missing.joinToString()} in $dir: run scripts/build-android.sh first.")
    }
}
tasks.named("preBuild") { dependsOn(checkNativeLibs) }
