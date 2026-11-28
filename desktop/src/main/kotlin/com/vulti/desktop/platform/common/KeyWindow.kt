// The device key's authorization window, enforced in code (Platform.kt
// contract): `ecdh` works only between `authorize(ms)` and the end of that
// window, and `authorize` works only right after a successful user check of
// the SAME platform (one check opens at most one window).
//
// Neither Windows nor Linux gives an unprivileged desktop process a hardware
// key that demands a fresh user check per ECDH the way the Secure Enclave or
// the Android keystore do (see WindowsKeys.kt and TpmKeys.kt for why), so on
// those systems this class is the enforcement; the TPM keeps the key from
// being copied off the machine, not from being used by code running as the
// user. SPEC.md 10.1 already says one site per approval is an app rule.
package com.vulti.desktop.platform.common

import com.vulti.desktop.platform.UserCheck
import uniffi.vulti_ffi.VultiException

/** One successful user check, waiting to be turned into one key window. */
class UserCheckGate(private val nanoTime: () -> Long = System::nanoTime) {
    private var grantedAt: Long? = null

    @Synchronized fun grant() { grantedAt = nanoTime() }

    /** True once per grant, and only within [GRANT_TTL_MS] of it. */
    @Synchronized fun take(): Boolean {
        val g = grantedAt ?: return false
        grantedAt = null
        return nanoTime() - g <= GRANT_TTL_MS * 1_000_000
    }

    @Synchronized fun clear() { grantedAt = null }

    companion object {
        /** How long a successful check may wait for its `authorize`. */
        const val GRANT_TTL_MS = 30_000L
    }
}

class KeyWindow(private val gate: UserCheckGate, private val nanoTime: () -> Long = System::nanoTime) {
    private var open = false
    private var until = 0L

    /** Opens the window for [windowMs]; throws DeviceKey unless a user check just succeeded. */
    @Synchronized fun authorize(windowMs: Long) {
        if (windowMs <= 0) { revoke(); return }
        if (!gate.take()) {
            open = false
            throw VultiException.DeviceKey("no user check")
        }
        open = true
        until = nanoTime() + windowMs * 1_000_000
    }

    @Synchronized fun revoke() {
        open = false
        gate.clear()
    }

    @Synchronized fun isOpen(): Boolean {
        if (open && nanoTime() - until > 0) open = false
        return open
    }

    /** Throws DeviceKey outside the window. */
    fun check() {
        if (!isOpen()) throw VultiException.DeviceKey("user not authenticated")
    }
}

/**
 * A UserCheck whose successes feed [gate]. [ask] does the real prompt and
 * returns true only when the system said the person verified.
 */
open class GatedUserCheck(
    private val gate: UserCheckGate,
    private val isAvailable: () -> Boolean,
    private val ask: (String) -> Boolean,
) : UserCheck {
    // LinkageError: a native library that does not load is a "no", not a crash.
    override fun available(): Boolean = try { isAvailable() } catch (e: Exception) { false } catch (e: LinkageError) { false }

    override fun verify(reason: String): Boolean {
        gate.clear()
        val ok = try { ask(reason) } catch (e: Exception) { false } catch (e: LinkageError) { false }
        if (ok) gate.grant()
        return ok
    }
}
