plugins {
    id("com.android.application")
}

android {
    namespace = "com.vulti.devicetest"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.vulti.devicetest"
        // 31 is the first Android version whose hardware keystore can do ECDH.
        minSdk = 31
        targetSdk = 36
        versionCode = 1
        versionName = "0.1"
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
}
