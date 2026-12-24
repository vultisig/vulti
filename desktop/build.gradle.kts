// Vulti for Windows and Linux: the Mac's role (any role in setup, unlock and
// Add device; rename host; browser host) on a PC. macOS is a development target only (VULTI_DEV=1 or os.name).
//
// Sources: this project's src/main/kotlin, plus, compiled in place and not
// copied, the protocol engine (android/vault/src/main/java/com/vulti/engine)
// and the UniFFI bindings (bindings/kotlin). The native core and the relay
// come from scripts/build-desktop.sh:
//   native/<jna prefix>/          libvulti_ffi for each OS (on the classpath, where JNA looks)
//   appResources/<os>-<arch>/     vulti-relay, shipped beside the app (compose.application.resources.dir)
// and libtailcat for this OS from scripts/build-tailcat.sh host (target/tailcat/lib),
// put on the classpath the same way (bundleTailcat, below). Without it the app
// works on the local network alone (docs/APP-PROTOCOL.md "Over tailcat").
// libvulti_net (iroh, on trial beside tailcat: "Over iroh") goes with it, from
// scripts/build-vulti-net.sh host (target/vulti-net/lib); without it the app
// uses tailcat alone.
import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    kotlin("jvm") version "2.4.21"
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21"
    id("org.jetbrains.compose") version "1.12.2"
}

group = "com.vulti"
// The release's version: -PvultiVersion=0.1.7, else a v* tag CI builds, else
// the last v* tag here (with "+dev" after it), else 0.0.0-dev. The app's About
// and `vulti-agent --version` show it. The installers keep packageVersion.
version = (findProperty("vultiVersion") as String?)
    ?: System.getenv("GITHUB_REF_NAME")?.takeIf { System.getenv("GITHUB_REF_TYPE") == "tag" && it.startsWith("v") }?.removePrefix("v")
    ?: try {
        val p = ProcessBuilder("git", "describe", "--tags", "--match", "v[0-9]*").directory(rootDir).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText().trim()
        if (p.waitFor() != 0 || !out.startsWith("v")) null
        else out.removePrefix("v").let { d -> Regex("^(.*)-\\d+-g[0-9a-f]+$").find(d)?.let { it.groupValues[1] + "+dev" } ?: d }
    } catch (_: Exception) { null }
    ?: "0.0.0-dev"

kotlin {
    jvmToolchain(17)
}

// libtailcat and libvulti_net for the OS this builds on, under JNA's resource
// prefix, named as JNA looks for them (tailcat.dll on Windows). Nothing for
// one that has not been built.
val bundleTailcat by tasks.registering(Sync::class) {
    val os = System.getProperty("os.name").lowercase()
    val arch = if (System.getProperty("os.arch").lowercase() in listOf("aarch64", "arm64")) "aarch64" else "x86-64"
    val prefix = when {
        os.startsWith("windows") -> "win32-$arch"
        os.contains("mac") || os.contains("darwin") -> "darwin-$arch"
        else -> "linux-$arch"
    }
    from(rootDir.resolve("../target/tailcat/lib")) {
        include("libtailcat.dylib", "libtailcat.so", "libtailcat.dll")
        rename("libtailcat\\.dll", "tailcat.dll")
        into(prefix)
    }
    from(rootDir.resolve("../target/vulti-net/lib")) {
        include("libvulti_net.dylib", "libvulti_net.so", "vulti_net.dll")
        into(prefix)
    }
    into(layout.buildDirectory.dir("tailcatNative"))
}

// The app's version at run time (Settings, About: Version; the foot of the locked home), as
// vulti-version.txt on the classpath.
val versionResource by tasks.registering {
    val v = version.toString()
    val out = layout.buildDirectory.dir("versionResource")
    inputs.property("version", v)
    outputs.dir(out)
    doLast { out.get().file("vulti-version.txt").asFile.writeText(v) }
}

sourceSets {
    main {
        kotlin.srcDir("../bindings/kotlin")
        // The engine only: com.vulti.app is the Android app.
        kotlin.srcDir("../android/vault/src/main/java")
        // Where the core (Rust) has taken over from Kotlin (engine/SitesBefore.kt, ListBefore.kt): -Pvulti.rust=on builds the app
        // with it. Without the property the app keeps the Kotlin, and the tests run the core's; with off, neither.
        kotlin.srcDir("../android/vault/src/rust/" + (if (findProperty("vulti.rust") == "on") "on" else "off"))
        kotlin.exclude("com/vulti/app/**")
        resources.srcDir("native")
        resources.srcDir(bundleTailcat)
        resources.srcDir(versionResource)
        // The languages (engine/Words.kt).
        resources.srcDir("../i18n")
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
    // Open on a PDF: its pages drawn in memory (no decrypted copy on disk).
    implementation("org.apache.pdfbox:pdfbox:3.0.8")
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
    // Opt in to another build with -Pvulti.core=release (the hidden picture key's hide is slow unoptimised).
    systemProperty("jna.library.path", rootDir.resolve("../target/${findProperty("vulti.core") ?: "debug"}").canonicalPath)
    // The relay test runs the real binary when it has been built for this system.
    val exe = if (System.getProperty("os.name").startsWith("Windows")) ".exe" else ""
    systemProperty("vulti.relay", rootDir.resolve("../target/debug/vulti-relay$exe").canonicalPath)
    // DevPlatform records the reminder instead of showing it in the tray.
    systemProperty("vulti.test", "1")
    systemProperty("vulti.rust", findProperty("vulti.rust") ?: "on")
    System.getProperty("vulti.time")?.let { systemProperty("vulti.time", it) } // SitesTest, ListTest
    // The tests read the English text.
    inputs.property("lang", providers.environmentVariable("VULTI_LANG").orElse("")) // ScreenshotTest
    systemProperty("user.language", "en")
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
            // The installers need MAJOR.MINOR.BUILD: 26.1 becomes 26.1.0. Anything else
            // (no tag here) stays 1.0.0, below every release.
            packageVersion = Regex("^(\\d+)\\.(\\d+)(?:\\.(\\d+))?").find(version.toString())
                ?.let { m -> "${m.groupValues[1]}.${m.groupValues[2]}.${m.groupValues[3].ifEmpty { "0" }}" }
                ?.takeIf { !it.startsWith("0.") } ?: "1.0.0"
            description = "Vulti password vault"
            copyright = "© 2026 The Vulti contributors"
            licenseFile.set(project.file("../LICENSE"))
            // vulti-relay per OS and architecture, and the Linux packaging files (assembleAppResources).
            appResourcesRootDir.set(appResourcesDir)
            modules("jdk.unsupported", "java.naming")
            windows {
                // The launcher, installer and Start-menu icon: 16 to 256 (packaging/windows/make-ico.sh).
                iconFile.set(project.file("packaging/windows/vulti.ico"))
                // Without these the installer adds no Start-menu entry at all.
                menu = true
                menuGroup = "Vulti"
                shortcut = true
                // %LOCALAPPDATA%\Programs\Vulti: apart from the data folder %LOCALAPPDATA%\Vulti,
                // which an uninstall or upgrade must never touch.
                installationPath = "Programs\\Vulti"
                perUserInstall = true
                // Keep: upgrades replace the same product.
                upgradeUuid = "6f3b1d2e-5a41-4c8e-9b77-2f0e8d1c4a90"
            }
            linux {
                // jpackage's own copy (/opt/vulti/lib/Vulti.png); the menu uses the
                // one postinst installs in /usr/share/icons.
                iconFile.set(project.file("packaging/linux/vulti.png"))
                appCategory = "Utility"
                rpmLicenseType = "Apache-2.0"
                // /opt/vulti, where packaging/linux/postinst looks for its files.
                packageName = "vulti"
            }
        }
    }
}

// What ships in the app's resources folder (lib/app/resources): the relay
// that scripts/build-desktop.sh put in appResources/<os>-<arch>/, and on Linux
// desktop/packaging/linux/ under packaging/ (postinst installs the polkit
// policy, the .desktop entry and the icon from there). On every system, the
// licences of the open-source code inside (scripts/build-licences.py).
val assembleAppResources by tasks.registering(Sync::class) {
    from("appResources")
    from("../site/licences.txt") { into("common") }
    for (arch in listOf("linux-x64", "linux-arm64")) from("packaging/linux") { into("$arch/packaging") }
    into(appResourcesDir)
}
tasks.matching { it.name.startsWith("prepareAppResources") }.configureEach { dependsOn(assembleAppResources) }

// The .deb and the .rpm run packaging/linux/postinst and postrm. Compose does
// not expose jpackage's resource folder, so packaging/linux/repack.sh opens
// each built package and adds them: to jpackage's maintainer scripts in the
// .deb, and to %post / %postun in the .rpm (rebuilt with rpmbuild and checked
// against the original). Needs dpkg-deb, and rpm, rpmbuild, rpm2cpio, cpio.
val repackScript = layout.projectDirectory.file("packaging/linux/repack.sh")
for ((kind, tasksNamed) in listOf("deb" to listOf("packageDeb", "packageReleaseDeb"), "rpm" to listOf("packageRpm", "packageReleaseRpm"))) {
    tasks.matching { it.name in tasksNamed }.configureEach {
        inputs.files(layout.projectDirectory.dir("packaging/linux").asFileTree.matching { include("postinst", "postrm", "repack.sh") })
        doLast {
            outputs.files.asFileTree.matching { include("**/*.$kind") }.forEach { pkg ->
                // Its output captured, not inherited: a forked Gradle daemon's own stdout is not the build log.
                val p = ProcessBuilder("sh", repackScript.asFile.path, kind, pkg.path, temporaryDir.resolve(kind).path)
                    .redirectErrorStream(true).start()
                val out = p.inputStream.bufferedReader().readText().trim()
                if (out.isNotEmpty()) logger.lifecycle(out)
                check(p.waitFor() == 0) { "packaging/linux/repack.sh $kind ${pkg.name} failed:\n$out" }
            }
        }
    }
}

// vulti-agent (docs/REMOTE-AGENT.md): the desktop's engine without its window,
// for an AI agent's server. `./gradlew agentDist` puts it in
// build/vulti-agent: lib/*.jar, bin/vulti-agent and bin/vulti-agent.cmd for
// Windows, plus a host-native Java runtime in runtime/.
// Only what the engine needs: no window on a server, so no Compose or Skia.
val agentRuntime by configurations.creating
dependencies {
    agentRuntime(kotlin("stdlib"))
    agentRuntime("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    agentRuntime("net.java.dev.jna:jna:5.17.0")
    agentRuntime("org.jmdns:jmdns:3.6.5")
}
// Build with the same Java 17 toolchain as the agent, even if Gradle runs on a newer JVM.
// JNA needs logging, coroutines use Unsafe and instrumentation, and EC is a dynamic provider.
val agentImage = tasks.register<Exec>("agentImage") {
    val jdk = javaToolchains.compilerFor { languageVersion.set(JavaLanguageVersion.of(17)) }.get().metadata
    val windows = System.getProperty("os.name").startsWith("Windows")
    val output = layout.buildDirectory.dir("agent-runtime").get().asFile
    inputs.property("jdk", jdk.javaRuntimeVersion)
    inputs.property("vendor", jdk.vendor)
    inputs.property("arch", System.getProperty("os.arch"))
    inputs.file(jdk.installationPath.file("release"))
    outputs.dir(output)
    commandLine(
        jdk.installationPath.file(if (windows) "bin/jlink.exe" else "bin/jlink").asFile,
        "--add-modules", "java.base,java.logging,java.instrument,jdk.unsupported,jdk.crypto.ec",
        "--strip-debug", "--no-header-files", "--no-man-pages", "--compress=2",
        "--output", output,
    )
    inputs.property("linkOptions", args.orEmpty())
    doFirst { output.deleteRecursively() } // jlink requires a new output directory.
}

val runtimeExecutables = listOf("bin/**", "lib/jspawnhelper")
val agentDist by tasks.registering(Sync::class) {
    val jar = tasks.named<Jar>("jar")
    into(layout.buildDirectory.dir("vulti-agent"))
    from("../site/licences.txt", "../LICENSE")
    into("runtime") {
        // jlink emits read-only legal files. Allow Sync to replace them on rebuild.
        from(agentImage) { exclude(runtimeExecutables); filePermissions { unix("rw-r--r--") } }
        from(agentImage) { include(runtimeExecutables); filePermissions { unix("rwxr-xr-x") } }
    }
    into("lib") {
        from(jar)
        from(agentRuntime)
    }
    into("bin") {
        from(project.file("packaging/agent/vulti-agent"), project.file("packaging/agent/vulti-agent.cmd"))
        filePermissions { unix("rwxr-xr-x") }
    }
}

// The release asset: vulti-agent-<os>-<arch>.tar.gz (one folder, vulti-agent/),
// with the core and libtailcat for the OS it is built on. CI builds it on each
// runner (-PagentRes=linux-x64, linux-arm64, macos-arm64, macos-x64,
// windows-x64); releases attach them, and the Mac's Password Health prompt
// downloads the Linux ones from releases/latest.
val agentTar by tasks.registering(Tar::class) {
    val res = run {
        val os = System.getProperty("os.name").lowercase()
        val arch = if (System.getProperty("os.arch").lowercase() in listOf("aarch64", "arm64")) "arm64" else "x64"
        (if (os.contains("mac") || os.contains("darwin")) "macos" else if (os.startsWith("windows")) "windows" else "linux") + "-$arch"
    }
    require((findProperty("agentRes") ?: res) == res) { "Build the agent on the target platform. This host builds $res." }
    // Gradle normalizes file modes in archives. Restore both launchers and the JVM helper.
    val executables = listOf("bin/**") + runtimeExecutables.map { "runtime/$it" }
    from(agentDist) { into("vulti-agent"); exclude(executables) }
    from(agentDist) { into("vulti-agent"); include(executables); filePermissions { unix("rwxr-xr-x") } }
    archiveFileName.set("vulti-agent-$res.tar.gz")
    destinationDirectory.set(layout.buildDirectory.dir("dist"))
    compression = Compression.GZIP
}
