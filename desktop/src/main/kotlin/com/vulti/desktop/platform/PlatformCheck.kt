// A diagnostic for a real Windows or Linux machine (desktop/PLATFORM-TESTING.md):
// exercises this system's Platform the way the app does and prints one line
// per check. It prints no key, secret or vault data: public-key
// fingerprints are the first 8 hex digits of SHA-256, and secret round trips
// print only "ok"/"FAILED".
//
//   java -cp '<app>/lib/app/*' com.vulti.desktop.platform.PlatformCheck [--browser <relay>] [--shared] [--watch]
//
// It uses the account's real keys (creating them if needed), exactly those
// the app will use.
package com.vulti.desktop.platform

import com.vulti.desktop.platform.common.Ec
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.nio.file.Files
import java.nio.file.Paths

object PlatformCheck {
    private fun fp(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).take(4).joinToString("") { "%02x".format(it) }

    private fun step(name: String, body: () -> String) {
        val r = try { body() } catch (e: Throwable) { "FAILED (${e.javaClass.simpleName}: ${e.message})" }
        println("%-28s %s".format(name, r))
    }

    @JvmStatic fun main(args: Array<String>) {
        val p = PlatformFactory.create(System.getProperty("os.name").orEmpty(), false)
        println("Vulti platform check: ${p.name}")
        step("dataDir") { p.dataDir.toString() }
        step("sharedDir") { p.sharedDir?.toString() ?: "none" }
        step("browserSocket") { p.browserSocket.toString() }
        step("secrets round trip") {
            val v = ByteArray(48).also { SecureRandom().nextBytes(it) }
            p.secrets.put("platform-check", v)
            val ok = p.secrets.get("platform-check")?.contentEquals(v) == true
            p.secrets.delete("platform-check")
            if (ok && p.secrets.get("platform-check") == null) "ok" else "FAILED"
        }
        step("identity key") {
            val pub = p.identityKey.publicKey()
            val msg = ByteArray(64).also { SecureRandom().nextBytes(it) }
            val der = p.identityKey.sign(msg)
            val ok = Signature.getInstance("SHA256withECDSA").run { initVerify(Ec.publicKey(pub)); update(msg); verify(der) }
            "${fp(pub)} signature ${if (ok) "verifies" else "DOES NOT VERIFY"}"
        }
        step("device key") {
            val k = p.deviceKey
            k.unavailableReason?.let { return@step "unavailable: $it" }
            "${fp(k.publicKey)} protection=${k.protection.label}"
        }
        step("ecdh before approval") {
            val peer = Ec.x963(Ec.generate().public as ECPublicKey)
            try { p.deviceKey.ecdh(peer); "FAILED: worked without approval" } catch (e: uniffi.vulti_ffi.VultiException.DeviceKey) { "refused (expected)" }
        }
        step("authorize without check") {
            try { p.deviceKey.authorize(15_000); "FAILED: opened without a user check" } catch (e: uniffi.vulti_ffi.VultiException.DeviceKey) { "refused (expected)" }
        }
        step("userCheck.available") { p.userCheck.available().toString() }
        step("userCheck.verify") {
            println("  (answer the system dialog now; cancel it the second time)")
            val yes = p.userCheck.verify("Vulti platform check")
            if (!yes) return@step "false (not verified)"
            p.deviceKey.authorize(15_000)
            val peer = Ec.generate()
            val got = p.deviceKey.ecdh(Ec.x963(peer.public as ECPublicKey))
            val want = Ec.ecdh(peer.private, p.deviceKey.publicKey)
            p.deviceKey.revoke()
            val after = try { p.deviceKey.ecdh(Ec.x963(peer.public as ECPublicKey)); "still works after revoke: FAILED" } catch (e: Exception) { "refused after revoke" }
            "true; ecdh ${if (got.contentEquals(want)) "matches software" else "DOES NOT MATCH"}; $after"
        }
        step("userCheck.verify (cancel)") { p.userCheck.verify("Vulti platform check: press Cancel").toString() + " (expected false)" }
        step("account") { "uid=${p.accounts.currentUid} name=${p.accounts.name(p.accounts.currentUid)}" }
        step("owner of a new file") {
            val f = Files.createTempFile("vulti-check", ".tmp")
            try { "${p.accounts.ownerOf(f)} (expected ${p.accounts.currentUid})" } finally { Files.deleteIfExists(f) }
        }
        if ("--shared" in args) step("shared folder") {
            val root = p.sharedDir ?: return@step "none"
            p.accounts.makeSharedDir(root)
            val dir = root.resolve("check-${p.accounts.currentUid}")
            p.accounts.makeSharedDir(dir)
            val f = dir.resolve("card.json")
            p.accounts.makeSharedFile(f, "{\"v\":1}".toByteArray())
            "wrote $f owner=${p.accounts.ownerOf(f)}"
        }
        val i = args.indexOf("--browser")
        if (i >= 0 && i + 1 < args.size) step("registerBrowserHost") {
            p.registerBrowserHost(Paths.get(args[i + 1]), "cdjidhmjomifpbpcpkfaafcplpjeffge")
                .joinToString(", ") { "${it.name}=${if (it.installed) "installed" else "absent"}" }
        }
        if ("--watch" in args) {
            println("Watching for session lock events (lock the screen, switch user, sleep); Ctrl+C to stop.")
            p.onSessionLock { println("${java.time.LocalTime.now()} lock event") }
            Thread.currentThread().join()
        }
    }
}
