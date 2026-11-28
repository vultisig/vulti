package com.vulti.desktop.platform.common

import com.vulti.engine.Json
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NativeHostTest {
    private val id = "cdjidhmjomifpbpcpkfaafcplpjeffge" // extension/manifest.json key, as BrowserService.swift

    @Test fun manifestIsTheMacsWithAWindowsPath() {
        val path = "C:\\Users\\Ann \"A\"\\AppData\\Local\\Vulti\\vulti-relay.exe"
        val m = Json.parseObject(NativeHost.manifest(path, id))
        assertEquals("com.vulti.host", m["name"])
        assertEquals("stdio", m["type"])
        assertEquals(path, m["path"])
        assertEquals(listOf("chrome-extension://$id/"), m["allowed_origins"])
        assertEquals("Vulti", m["description"])
        assertEquals(setOf("allowed_origins", "description", "name", "path", "type"), m.keys)
    }

    @Test fun refusesABadExtensionId() {
        assertFailsWith<IllegalArgumentException> { NativeHost.manifest("/x", "abc") }
        assertFailsWith<IllegalArgumentException> { NativeHost.manifest("/x", "cdjidhmjomifpbpcpkfaafcplpjeffg\"") }
        assertFalse(NativeHost.validExtensionId("Cdjidhmjomifpbpcpkfaafcplpjeffge"))
        assertTrue(NativeHost.validExtensionId(id))
    }

    @Test fun windowsRegistryKeys() {
        val keys = NativeHost.windowsBrowsers.associate { it.name to it.registryKey }
        assertEquals("Software\\Google\\Chrome\\NativeMessagingHosts\\com.vulti.host", keys["Chrome"])
        assertEquals("Software\\Microsoft\\Edge\\NativeMessagingHosts\\com.vulti.host", keys["Edge"])
        assertEquals("Software\\BraveSoftware\\Brave-Browser\\NativeMessagingHosts\\com.vulti.host", keys["Brave"])
        assertEquals("Software\\Chromium\\NativeMessagingHosts\\com.vulti.host", keys["Chromium"])
    }

    @Test fun linuxManifestFolders() {
        val home = Paths.get("/home/ann")
        val locs = NativeHost.linuxLocations(home, home.resolve(".config")).associateBy { it.name }
        assertEquals(Paths.get("/home/ann/.config/google-chrome/NativeMessagingHosts"), locs["Chrome"]!!.manifestDir)
        assertEquals(Paths.get("/home/ann/.config/chromium/NativeMessagingHosts"), locs["Chromium"]!!.manifestDir)
        assertEquals(Paths.get("/home/ann/.config/BraveSoftware/Brave-Browser/NativeMessagingHosts"), locs["Brave"]!!.manifestDir)
        assertEquals(Paths.get("/home/ann/.config/microsoft-edge/NativeMessagingHosts"), locs["Edge"]!!.manifestDir)
        val fp = locs["Chrome (Flatpak)"]!!
        assertEquals("com.google.Chrome", fp.flatpakId)
        assertEquals(Paths.get("/home/ann/.var/app/com.google.Chrome/config/google-chrome/NativeMessagingHosts"), fp.manifestDir)
        assertNull(locs["Chrome"]!!.flatpakId)
    }

    @Test fun flatpakWrapperQuotesThePath() {
        val w = NativeHost.flatpakWrapper("/opt/vulti/lib/it's/vulti-relay")
        assertTrue(w.startsWith("#!/bin/sh\n"))
        assertTrue(w.contains("exec flatpak-spawn --host '/opt/vulti/lib/it'\\''s/vulti-relay' \"\$@\""))
    }

    @Test fun openAcceptsLinksAndPlainFilesOnly() {
        val files = setOf("/home/ann/report.pdf", "C:\\Users\\ann\\a.pdf", "/home/ann/run.sh", "C:\\x\\setup.EXE", "/home/ann/dir")
        val isFile = { p: String -> p in files }
        assertNull(OpenTarget.refuse("https://example.com/a?b", isFile))
        assertNull(OpenTarget.refuse("HTTP://example.com", isFile))
        assertNull(OpenTarget.refuse("mailto:a@example.com", isFile))
        assertNull(OpenTarget.refuse("/home/ann/report.pdf", isFile))
        assertNull(OpenTarget.refuse("C:\\Users\\ann\\a.pdf", isFile))
        assertNull(OpenTarget.refuse("/home/ann/dir", isFile))
        assertNotNull(OpenTarget.refuse("file:///etc/passwd", isFile))
        assertNotNull(OpenTarget.refuse("javascript:alert(1)", isFile))
        assertNotNull(OpenTarget.refuse("ms-settings:", isFile))
        assertNotNull(OpenTarget.refuse("/home/ann/run.sh", isFile))
        assertNotNull(OpenTarget.refuse("C:\\x\\setup.EXE", isFile))
        assertNotNull(OpenTarget.refuse("/nope.pdf", isFile))
        assertNotNull(OpenTarget.refuse("--help", isFile))
        assertNotNull(OpenTarget.refuse("https://a\nb", isFile))
        assertNotNull(OpenTarget.refuse("", isFile))
    }
}
