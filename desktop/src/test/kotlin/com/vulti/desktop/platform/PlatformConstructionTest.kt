package com.vulti.desktop.platform

import com.vulti.desktop.platform.linux.LinuxPlatform
import com.vulti.desktop.platform.windows.WindowsPlatform
import uniffi.vulti_ffi.VultiException
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Both OS platforms must construct anywhere without touching native code,
 * and degrade (not crash) when their native pieces are missing, which on
 * this development Mac they all are. user.home is pointed at a temporary
 * folder so nothing is written to the real one.
 */
class PlatformConstructionTest {
    private fun <T> withHome(body: (java.nio.file.Path) -> T): T {
        val old = System.getProperty("user.home")
        val tmp = Files.createTempDirectory("vulti-home")
        System.setProperty("user.home", tmp.toString())
        try { return body(tmp) } finally { System.setProperty("user.home", old) }
    }

    private val onMac = System.getProperty("os.name").lowercase().startsWith("mac")

    @Test fun linuxConstructsAndDegrades(): Unit = withHome { home ->
        val p = LinuxPlatform()
        assertEquals("Linux", p.name)
        if (System.getenv("XDG_DATA_HOME") == null) assertEquals(home.resolve(".local/share/vulti"), p.dataDir)
        assertTrue(p.userCheck.verify("x") == false || !onMac)
        if (onMac && System.getenv("VULTI_DEV") != "1") {
            // No /dev/tpmrm0, no libsecret: the message the UI shows.
            assertEquals(LinuxPlatform.NO_KEYS_MESSAGE, p.deviceKey.unavailableReason)
            assertFailsWith<VultiException.DeviceKey> { p.deviceKey.publicKey }
            assertFailsWith<VultiException.DeviceKey> { p.identityKey.publicKey() }
            p.deviceKey.revoke()
        }
        assertNotNull(p.browserSocket)
    }

    @Test fun linuxRegistersFirefoxAndReportsSandboxedOnes(): Unit = withHome { home ->
        // Only the temporary home is touched (XDG_CONFIG_HOME would point the Chromium folders elsewhere).
        if (System.getenv("XDG_CONFIG_HOME") != null) return@withHome
        // Linux paths in the manifest: not on Windows, where /opt/... becomes D:\opt\...
        if (System.getProperty("os.name").lowercase().startsWith("windows")) return@withHome
        Files.createDirectories(home.resolve(".mozilla/firefox"))
        Files.createDirectories(home.resolve("snap/firefox/common"))
        val rows = LinuxPlatform().registerBrowserHost(java.nio.file.Paths.get("/opt/vulti/vulti-relay"), "cdjidhmjomifpbpcpkfaafcplpjeffge")
            .associateBy { it.name }
        assertEquals(BrowserTarget("Firefox", true), rows["Firefox"])
        assertEquals(BrowserTarget("Firefox (Snap)", true, "Not supported"), rows["Firefox (Snap)"])
        assertTrue("Firefox (Flatpak)" !in rows)
        assertEquals(false, rows["Chrome"]?.installed)
        val m = com.vulti.engine.Json.parseObject(String(Files.readAllBytes(home.resolve(".mozilla/native-messaging-hosts/com.vulti.host.json"))))
        assertEquals(listOf("vulti@vulti.app"), m["allowed_extensions"])
        assertEquals("/opt/vulti/vulti-relay", m["path"])
        // Nothing written for Chrome, which has not run here.
        assertTrue(!Files.exists(home.resolve(".config/google-chrome")))
    }

    @Test fun linuxLeavesAnXdgOnlyFirefoxAlone(): Unit = withHome { home ->
        if (System.getenv("XDG_CONFIG_HOME") != null) return@withHome
        Files.createDirectories(home.resolve(".config/mozilla/firefox"))
        val rows = LinuxPlatform().registerBrowserHost(java.nio.file.Paths.get("/opt/vulti/vulti-relay"), "cdjidhmjomifpbpcpkfaafcplpjeffge")
        assertEquals(BrowserTarget("Firefox", true, "Not supported"), rows.single { it.name == "Firefox" })
        // ~/.mozilla would make this Firefox look for its profiles there instead.
        assertTrue(!Files.exists(home.resolve(".mozilla")))
    }

    @Test fun windowsConstructsAndDegrades(): Unit = withHome { home ->
        val p = WindowsPlatform()
        assertEquals("Windows", p.name)
        if (System.getenv("LOCALAPPDATA") == null) assertEquals(home.resolve("AppData/Local/Vulti"), p.dataDir)
        assertEquals(p.dataDir.resolve("browser.sock"), p.browserSocket)
        if (onMac) {
            // No ncrypt.dll / combase.dll here.
            assertNotNull(p.deviceKey.unavailableReason)
            assertFailsWith<VultiException.DeviceKey> { p.deviceKey.ecdh(ByteArray(65)) }
            assertFailsWith<VultiException.DeviceKey> { p.identityKey.sign(byteArrayOf(1)) }
            assertEquals(false, p.userCheck.available())
            assertEquals(false, p.userCheck.verify("Get example.com"))
        }
    }
}
