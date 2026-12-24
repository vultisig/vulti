// The update check's driver (check.py runs it), compiled against an installed
// Vulti's own jars, so the code that makes a vault is the code that shipped:
//   ../gradlew -p . jar -PappDir=/opt/vulti/lib/app -Pout=old
plugins { kotlin("jvm") version "2.4.21" }

repositories { mavenCentral() }
kotlin { jvmToolchain(17) }
sourceSets { main { kotlin.srcDir("src") } }

val appDir = providers.gradleProperty("appDir")
val out = providers.gradleProperty("out").orElse("driver")
// One build folder for each version: both stay on disk for check.py.
layout.buildDirectory = file("build/${out.get()}")
dependencies { compileOnly(fileTree(appDir.get()) { include("*.jar") }) }
tasks.jar { archiveFileName = "driver.jar" }
