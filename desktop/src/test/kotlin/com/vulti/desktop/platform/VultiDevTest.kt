package com.vulti.desktop.platform

import com.vulti.desktop.platform.dev.DevPlatform
import com.vulti.desktop.platform.dev.DevWindowsAccounts
import com.vulti.desktop.platform.windows.WindowsPlatform
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * VULTI_DEV=1 is the only development unlock gate, and a packaged app
 * ignores it, so Windows Hello and the real OS platform stay in charge.
 */
class VultiDevTest {
    @Test fun onlyExactOneEnablesDev() {
        assertTrue(vultiDevEnabled("1"))
        assertFalse(vultiDevEnabled(null))
        assertFalse(vultiDevEnabled(""))
        assertFalse(vultiDevEnabled("0"))
        assertFalse(vultiDevEnabled("true"))
        assertFalse(vultiDevEnabled("yes"))
        assertFalse(vultiDevEnabled("1 "))
    }

    @Test fun aPackagedAppIgnoresIt() {
        assertTrue(vultiDevEnabled("1", packaged = false))
        assertFalse(vultiDevEnabled("1", packaged = true))
        assertFalse(packagedApp())
        // What jpackage's launcher sets.
        System.setProperty("jpackage.app-path", "/opt/vulti/bin/Vulti")
        try {
            assertTrue(packagedApp())
            assertFalse(vultiDevEnabled("1"))
        } finally {
            System.clearProperty("jpackage.app-path")
        }
        assertTrue(vultiDevEnabled("1"))
    }

    @Test fun factorySendsDevToDevPlatformOnWindowsAndLinux() {
        val dir = Files.createTempDirectory("vulti-dev-factory")
        val old = System.getProperty("user.home")
        System.setProperty("user.home", dir.toString())
        try {
            val winDev = PlatformFactory.create("Windows 11", true)
            val linuxDev = PlatformFactory.create("Linux", true)
            assertTrue(winDev is DevPlatform, winDev.name)
            assertTrue(linuxDev is DevPlatform, linuxDev.name)
            assertTrue(winDev.userCheck.available())
            assertTrue(winDev.userCheck.verify("Unlock vault"))
        } finally {
            System.setProperty("user.home", old)
        }
    }

    @Test fun factoryWithoutDevKeepsTheOsPlatform() {
        val win = PlatformFactory.create("Windows Server 2022", false)
        val linux = PlatformFactory.create("Linux", false)
        assertTrue(win is WindowsPlatform, win.name)
        assertTrue(linux is com.vulti.desktop.platform.linux.LinuxPlatform, linux.name)
    }

    // VULTI_DEV=1 never reaches WindowsHello: the factory picks DevPlatform
    // (factorySendsDevToDevPlatformOnWindowsAndLinux), whose user check asks nothing.

    @Test fun devPlatformUnlocksWithoutAUserCheckDialog() {
        val dir = Files.createTempDirectory("vulti-dev-unlock")
        val p = DevPlatform(dataDir = dir)
        assertTrue(p.userCheck.available())
        assertTrue(p.userCheck.verify("Unlock vault"))
        assertEquals(KeyProtection.SOFTWARE_FILE, p.deviceKey.protection)
    }

    @Test fun windowsDevAccountsDoNotNeedWin32() {
        val dir = Files.createTempDirectory("vulti-dev-acct")
        val file = dir.resolve("note.txt")
        val a = DevWindowsAccounts()
        a.makeSharedDir(dir.resolve("shared"))
        a.makeSharedFile(file, byteArrayOf(1, 2, 3))
        assertEquals(1L, a.currentUid)
        assertEquals(1L, a.ownerOf(file))
        assertEquals(System.getProperty("user.name"), a.name(1))
    }
}
