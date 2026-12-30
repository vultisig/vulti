package com.vulti.desktop.platform.linux

import com.vulti.desktop.platform.common.Ec
import java.io.File
import java.nio.file.Paths
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LinuxPureTest {
    private fun hex(s: String) = s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test fun primaryTemplateIsTheTcgEccSrkTemplate() {
        val expected = hex(
            "005a" + // TPM2B size = 90
                "0023 000b 00030472 0000" + // ECC, SHA-256, attributes, empty authPolicy
                "0006 0080 0043" + // AES-128-CFB
                "0010" + // scheme NULL
                "0003" + // NIST P-256
                "0010" + // kdf NULL
                "0020" + "00".repeat(32) + "0020" + "00".repeat(32), // unique x, y
        )
        assertContentEquals(expected, TpmWire.primaryTemplate())
    }

    @Test fun childTemplates() {
        assertContentEquals(hex("0016 0023 000b 00020472 0000 0010 0010 0003 0010 0000 0000"), TpmWire.deviceTemplate())
        assertContentEquals(hex("0018 0023 000b 00040472 0000 0010 0018 000b 0003 0010 0000 0000"), TpmWire.identityTemplate())
    }

    @Test fun smallStructures() {
        assertContentEquals(hex("0004 0000 0000"), TpmWire.emptySensitiveCreate())
        assertContentEquals(hex("0000"), TpmWire.emptyData())
        assertContentEquals(hex("00000000"), TpmWire.emptyPcrSelection())
        assertContentEquals(hex("0010"), TpmWire.nullSigScheme())
        assertContentEquals(hex("8024 40000007 0000"), TpmWire.nullHashcheck())
        val d = ByteArray(32) { it.toByte() }
        assertContentEquals(byteArrayOf(0, 32) + d, TpmWire.digest(d))
    }

    @Test fun eccPointAndPublicParse() {
        val pub = Ec.x963(Ec.generate().public as ECPublicKey)
        val x = pub.copyOfRange(1, 33)
        val y = pub.copyOfRange(33, 65)
        val point = TpmWire.eccPoint(x, y)
        assertEquals(2 + 68, point.size)
        assertContentEquals(byteArrayOf(0, 68, 0, 32), point.copyOfRange(0, 4))
        assertContentEquals(x, TpmWire.pointX(point))
        // A TPM2B_PUBLIC as the TPM returns it for the device key: the template with unique filled in.
        val t = TpmWire.Writer().u16(TpmWire.ALG_ECC).u16(TpmWire.ALG_SHA256).u32(TpmWire.DEVICE_ATTRS).tpm2b(ByteArray(0))
            .u16(TpmWire.ALG_NULL).u16(TpmWire.ALG_NULL).u16(TpmWire.ECC_NIST_P256).u16(TpmWire.ALG_NULL).tpm2b(x).tpm2b(y).bytes()
        val (px, py) = TpmWire.publicXY(TpmWire.Writer().tpm2b(t).bytes())
        assertContentEquals(pub, Ec.x963(px, py))
        // And for the primary (symmetric set) and identity (scheme with hash).
        val (sx, _) = TpmWire.publicXY(TpmWire.primaryTemplate())
        assertContentEquals(ByteArray(32), sx)
        val (ix, iy) = TpmWire.publicXY(TpmWire.identityTemplate())
        assertEquals(0, ix.size + iy.size)
    }

    @Test fun ecdsaSignatureToDer() {
        val kp = Ec.generate()
        val msg = ByteArray(50).also { SecureRandom().nextBytes(it) }
        val der = Signature.getInstance("SHA256withECDSA").run { initSign(kp.private); update(msg); sign() }
        val rs = Ec.derToRaw(der)
        // TPMT_SIGNATURE as the TPM marshals it: sigAlg, hash, r and s as TPM2B (minimal or fixed length).
        val r = rs.copyOfRange(0, 32).dropWhile { it == 0.toByte() }.toByteArray()
        val tpm = TpmWire.Writer().u16(TpmWire.ALG_ECDSA).u16(TpmWire.ALG_SHA256).tpm2b(r).tpm2b(rs.copyOfRange(32, 64)).bytes()
        val (tr, ts) = TpmWire.ecdsaRS(tpm)
        val out = Ec.rsToDer(Ec.pad(tr), Ec.pad(ts))
        assertTrue(Signature.getInstance("SHA256withECDSA").run { initVerify(kp.public); update(msg); verify(out) })
    }

    @Test fun blobsRoundTrip() {
        val pub = ByteArray(90) { 1 }
        val priv = ByteArray(222) { 2 }
        val (p, q) = TpmWire.unpackBlobs(TpmWire.packBlobs(pub, priv))
        assertContentEquals(pub, p)
        assertContentEquals(priv, q)
    }

    @Test fun polkitSubject() {
        val stat = "4242 (java (weird) name) S 1 4242 4242 0 -1 4194560 100 0 0 0 5 3 0 0 20 0 30 0 987654 123456 789"
        assertEquals(987654L, PolkitInfo.startTime(stat))
        assertEquals("4242,987654", PolkitInfo.subject(4242, stat))
        assertNull(PolkitInfo.startTime("garbage"))
        assertEquals(listOf("pkcheck", "--action-id", "org.vulti.desktop.verify", "--process", "1,2", "--allow-user-interaction"), PolkitInfo.command("1,2"))
        assertTrue(PolkitInfo.isAgent("/usr/libexec/polkit-gnome-authentication-agent-1"))
        assertTrue(PolkitInfo.isAgent("/usr/lib/x86_64-linux-gnu/libexec/polkit-kde-authentication-agent-1"))
        assertTrue(PolkitInfo.isAgent("/usr/bin/gnome-shell"))
        assertFalse(PolkitInfo.isAgent("/usr/bin/bash"))
    }

    private fun packaging(name: String): File {
        // Tests run with the working directory at desktop/.
        return listOf(File("packaging/linux/$name"), File("desktop/packaging/linux/$name")).first { it.exists() }
    }

    @Test fun policyFileAsksTheUserEveryTime() {
        val f = DocumentBuilderFactory.newInstance().apply {
            // Do not fetch the DTD.
            setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
        }
        val doc = f.newDocumentBuilder().parse(packaging("org.vulti.desktop.policy"))
        val actions = doc.getElementsByTagName("action")
        assertEquals(1, actions.length)
        assertEquals(PolkitInfo.ACTION, actions.item(0).attributes.getNamedItem("id").nodeValue)
        fun text(tag: String) = doc.getElementsByTagName(tag).item(0).textContent.trim()
        assertEquals("auth_self", text("allow_active"))
        assertEquals("no", text("allow_any"))
        assertEquals("no", text("allow_inactive"))
    }

    @Test fun desktopEntryHandlesOtpauth() {
        val lines = packaging("vulti.desktop").readLines()
        assertTrue("[Desktop Entry]" == lines.first())
        assertTrue(lines.any { it.startsWith("Categories=") && it.contains("Utility;") })
        assertTrue(lines.any { it == "MimeType=x-scheme-handler/otpauth;" })
        assertTrue(lines.any { it.startsWith("Exec=") && it.endsWith(" %u") })
        assertTrue(lines.any { it == "Icon=vulti" })
        assertTrue(packaging("vulti.png").length() > 0)
    }

    @Test fun xdgPaths() {
        val home = Paths.get("/home/ann")
        val none = { _: String -> null }
        assertEquals(Paths.get("/home/ann/.local/share/vulti"), LinuxPaths.dataDir(none, home))
        assertEquals(Paths.get("/data/vulti"), LinuxPaths.dataDir({ if (it == "XDG_DATA_HOME") "/data" else null }, home))
        assertEquals(Paths.get("/home/ann/.local/share/vulti"), LinuxPaths.dataDir({ if (it == "XDG_DATA_HOME") "rel" else null }, home))
        assertEquals(Paths.get("/run/user/1000/vulti/browser.sock"), LinuxPaths.browserSocket({ if (it == "XDG_RUNTIME_DIR") "/run/user/1000" else null }, home))
        assertEquals(Paths.get("/d/browser.sock"), LinuxPaths.browserSocket(none, Paths.get("/d")))
        assertEquals(Paths.get("/home/ann/.config"), LinuxPaths.configHome(none, home))
    }

    @Test fun passwd() {
        val text = "root:x:0:0:root:/root:/bin/bash\nann:x:1000:1000:Ann Smith,,,:/home/ann:/bin/bash\nbob:x:1001:1001::/home/bob:/bin/sh\n"
        assertEquals("ann" to "Ann Smith", Passwd.lookup(text, 1000))
        assertEquals("bob" to null, Passwd.lookup(text, 1001))
        assertNull(Passwd.lookup(text, 1002))
    }

    /** An account can set its own full name, so the login name always shows, also where a name is cut. */
    @Test fun accountIsShownByItsLoginName() {
        assertEquals("ann (Ann Smith)", Passwd.display("ann", "Ann Smith"))
        assertEquals("bob (Ann Smith)", Passwd.display("bob", "Ann Smith"))
        assertEquals("bob", Passwd.display("bob", null))
        assertEquals("bob", Passwd.display("bob", "bob"))
        val cut = com.vulti.desktop.core.SharedFolder.cleanName(Passwd.display("bob", "Ann Smith " + "x".repeat(100)))
        assertTrue(cut!!.startsWith("bob (Ann Smith"))
    }

    @Test fun lockDecisions() {
        val s = LockDecision.SESSION_INTERFACE
        assertTrue(LockDecision.onPropertiesChanged(s, mapOf("LockedHint" to true)))
        assertTrue(LockDecision.onPropertiesChanged(s, mapOf("Active" to false)))
        assertFalse(LockDecision.onPropertiesChanged(s, mapOf("LockedHint" to false, "Active" to true)))
        assertFalse(LockDecision.onPropertiesChanged(s, mapOf("IdleHint" to true)))
        assertFalse(LockDecision.onPropertiesChanged("org.freedesktop.login1.User", mapOf("Active" to false)))
    }

    /** Join's NetworkManager connection: the SSID as bytes, wpa-psk for WPA, a WEP key or passphrase, nothing for an open one. */
    @Test fun wifiSettings() {
        val wpa = NmWifi.settings(com.vulti.desktop.platform.WifiNetwork("Café", "secret pw", "WPA"), "u-1")
        assertEquals("Café", wpa["connection"]!!["id"]!!.value)
        assertEquals("u-1", wpa["connection"]!!["uuid"]!!.value)
        assertEquals("802-11-wireless", wpa["connection"]!!["type"]!!.value)
        assertContentEquals("Café".toByteArray(), wpa["802-11-wireless"]!!["ssid"]!!.value as ByteArray)
        assertEquals("ay", wpa["802-11-wireless"]!!["ssid"]!!.sig)
        assertEquals("Café", NmWifi.ssidOf(wpa))
        assertEquals("wpa-psk", wpa["802-11-wireless-security"]!!["key-mgmt"]!!.value)
        assertEquals("secret pw", wpa["802-11-wireless-security"]!!["psk"]!!.value)
        val open = NmWifi.settings(com.vulti.desktop.platform.WifiNetwork("Cafe", "", "None"))
        assertNull(open["802-11-wireless-security"])
        assertNull(open["802-11-wireless"]!!["security"])
        fun wepType(key: String) = (NmWifi.settings(com.vulti.desktop.platform.WifiNetwork("Old", key, "WEP"))["802-11-wireless-security"]!!["wep-key-type"]!!.value as org.freedesktop.dbus.types.UInt32).toInt()
        assertEquals(1, wepType("abcde"))
        assertEquals(1, wepType("0123456789"))
        assertEquals(2, wepType("a long passphrase"))
    }
}

