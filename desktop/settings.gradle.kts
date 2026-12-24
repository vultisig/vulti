// The Windows / Linux desktop app (Compose Multiplatform Desktop). Standalone:
// not part of android/. It compiles the engine from android/vault and the
// UniFFI bindings from bindings/kotlin in place (build.gradle.kts).
pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
        google()
    }
}
dependencyResolutionManagement {
    repositories {
        mavenCentral()
        google()
    }
}
rootProject.name = "vulti-desktop"
