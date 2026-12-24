buildscript {
    dependencies {
        // AGP 9's built-in Kotlin defaults to KGP 2.2.10; Compose 1.13 is built
        // with Kotlin 2.4, so the compiler must be at least that.
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.21")
    }
}

plugins {
    id("com.android.application") version "9.5.3" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21" apply false
}
