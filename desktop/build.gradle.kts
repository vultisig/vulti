// Vulti for Windows and Linux: the Mac's role (device 1, setup host, browser
// host) on a PC. macOS is a development target only (VULTI_DEV=1 or os.name).
//
// Sources: this project's src/main/kotlin, plus, compiled in place and not
// copied, the protocol engine (android/vault/src/main/java/com/vulti/engine)
// and the UniFFI bindings (bindings/kotlin). The native core and the relay
// come from scripts/build-desktop.sh:
//   native/<jna prefix>/          libvulti_ffi for each OS (on the classpath, where JNA looks)
//   appResources/<os>-<arch>/     vulti-relay, shipped beside the app (compose.application.resources.dir)
import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    kotlin("jvm") version "2.4.21"
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21"
    id("org.jetbrains.compose") version "1.12.2"
}

group = "com.vulti"
version = "1.0.0"

kotlin {
    jvmToolchain(17)
}

sourceSets {
    main {
        kotlin.srcDir("../bindings/kotlin")
        // The engine only: com.vulti.app is the Android app.
        kotlin.srcDir("../android/vault/src/main/java")
        kotlin.exclude("com/vulti/app/**")
        resources.srcDir("native")
    }
}

dependencies {
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.10.2")
    implementation("net.java.dev.jna:jna:5.17.0")
    implementation("net.java.dev.jna:jna-platform:5.17.0")
    implementation("com.google.zxing:core:3.5.3")
    implementation("org.jmdns:jmdns:3.6.5")
    // Linux: logind / screensaver signals and the Secret Service (platform/linux).
    implementation("com.github.hypfvieh:dbus-java-core:5.2.2")
    implementation("com.github.hypfvieh:dbus-java-transport-native-unixsocket:5.2.2")

    testImplementation(kotlin("test"))
    // UI tests (runComposeUiTest) and the offscreen screenshots (ui/ScreenshotTest).
    @OptIn(org.jetbrains.compose.ExperimentalComposeLibrary::class)
    testImplementation(compose.uiTest)
}

tasks.test {
    useJUnitPlatform()
    // The debug core from `cargo build -p vulti-ffi`, which must match bindings/kotlin.
    systemProperty("jna.library.path", rootDir.resolve("../target/debug").canonicalPath)
    // The relay test runs the real binary when it has been built for this Mac.
    systemProperty("vulti.relay", rootDir.resolve("../target/debug/vulti-relay").canonicalPath)
    maxHeapSize = "2g"
    testLogging {
        events("passed", "failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showStandardStreams = false
    }
}

// Assembled by assembleAppResources, below.
val appResourcesDir = layout.buildDirectory.dir("appResources")

compose.desktop {
    application {
        mainClass = "com.vulti.desktop.MainKt"
        jvmArgs += listOf("-Xmx512m")
        nativeDistributions {
            targetFormats(TargetFormat.Msi, TargetFormat.Exe, TargetFormat.Deb, TargetFormat.Rpm)
            packageName = "Vulti"
            vendor = "Vulti"
            packageVersion = "1.0.0"
            description = "Vulti password vault"
            // vulti-relay per OS and architecture, and the Linux packaging files (assembleAppResources).
            appResourcesRootDir.set(appResourcesDir)
            modules("jdk.unsupported", "java.naming")
            windows {
                menuGroup = "Vulti"
                // %LOCALAPPDATA%\Programs\Vulti: apart from the data folder %LOCALAPPDATA%\Vulti,
                // which an uninstall or upgrade must never touch.
                installationPath = "Programs\\Vulti"
                perUserInstall = true
                // Keep: upgrades replace the same product.
                upgradeUuid = "6f3b1d2e-5a41-4c8e-9b77-2f0e8d1c4a90"
            }
            linux {
                appCategory = "Utility"
                // /opt/vulti, where packaging/linux/postinst looks for its files.
                packageName = "vulti"
            }
        }
    }
}

// What ships in the app's resources folder (lib/app/resources): the relay
// that scripts/build-desktop.sh put in appResources/<os>-<arch>/, and on Linux
// desktop/packaging/linux/ under packaging/ (postinst installs the polkit
// policy, the .desktop entry and the icon from there).
val assembleAppResources by tasks.registering(Sync::class) {
    from("appResources")
    for (arch in listOf("linux-x64", "linux-arm64")) from("packaging/linux") { into("$arch/packaging") }
    into(appResourcesDir)
}
tasks.matching { it.name.startsWith("prepareAppResources") }.configureEach { dependsOn(assembleAppResources) }

// The Debian package runs packaging/linux/postinst and postrm. Compose does
// not expose jpackage's resource folder, so the built .deb is opened and
// each script appended to jpackage's own maintainer script of that name.
val linuxScripts = layout.projectDirectory.dir("packaging/linux")
tasks.matching { it.name == "packageDeb" || it.name == "packageReleaseDeb" }.configureEach {
    doLast {
        fun sh(vararg cmd: String) {
            val p = ProcessBuilder(*cmd).inheritIO().start()
            check(p.waitFor() == 0) { "${cmd.first()} failed" }
        }
        outputs.files.asFileTree.matching { include("**/*.deb") }.forEach { deb ->
            val work = temporaryDir.resolve("deb")
            work.deleteRecursively()
            sh("dpkg-deb", "-R", deb.path, work.path)
            for (name in listOf("postinst", "postrm")) {
                val target = work.resolve("DEBIAN/$name")
                val theirs = if (target.exists()) target.readText().trimEnd().removeSuffix("exit 0").trimEnd() + "\n\n" else "#!/bin/sh\n"
                val ours = linuxScripts.file(name).asFile.readText().lines().dropWhile { it.startsWith("#!") }.joinToString("\n")
                target.writeText(theirs + "# --- Vulti (desktop/packaging/linux/$name)\n(\n" + ours + "\n) || exit 1\n")
                target.setExecutable(true, false)
            }
            sh("dpkg-deb", "--root-owner-group", "-b", work.path, deb.path)
        }
    }
}
