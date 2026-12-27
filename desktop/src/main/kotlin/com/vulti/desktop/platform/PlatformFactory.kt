// Picks the Platform for the system the app runs on. The Windows and Linux
// implementations are loaded by name, so the core and the tests compile and
// run without them (they live in platform/windows and platform/linux).
package com.vulti.desktop.platform

import com.vulti.desktop.platform.dev.DevPlatform

object PlatformFactory {
    const val WINDOWS = "com.vulti.desktop.platform.windows.WindowsPlatform"
    const val LINUX = "com.vulti.desktop.platform.linux.LinuxPlatform"

    @Volatile private var chosen: Platform? = null

    /** The one Platform of this process: macOS and, from the build tree, VULTI_DEV=1 get the development platform. */
    fun forThisSystem(): Platform = chosen ?: synchronized(this) {
        chosen ?: create(System.getProperty("os.name").orEmpty(), vultiDevEnabled()).also { chosen = it }
    }

    fun create(osName: String, dev: Boolean): Platform {
        val os = osName.lowercase()
        return when {
            dev || os.startsWith("mac") || os.startsWith("darwin") -> DevPlatform()
            os.startsWith("windows") -> load(WINDOWS)
            os.startsWith("linux") -> load(LINUX)
            else -> throw IllegalStateException("Vulti does not run on $osName")
        }
    }

    private fun load(className: String): Platform {
        val c = try {
            Class.forName(className)
        } catch (e: ClassNotFoundException) {
            throw IllegalStateException("this build has no $className", e)
        }
        return c.getDeclaredConstructor().newInstance() as Platform
    }
}
