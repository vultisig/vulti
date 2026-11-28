// Keys that are opened (or created) on first use, never in the Platform
// constructor, and retried after a failure (a busy TPM, a keyring that was
// still starting) instead of failing for the life of the process.
package com.vulti.desktop.platform.common

import com.vulti.desktop.platform.DeviceKey
import com.vulti.desktop.platform.KeyProtection
import uniffi.vulti_ffi.IdentityKeyProvider
import uniffi.vulti_ffi.VultiException

class LazyDeviceKey(private val window: KeyWindow, private val load: () -> DeviceKey) : DeviceKey {
    @Volatile private var key: DeviceKey? = null
    @Volatile private var lastFailure: String? = null

    @Synchronized private fun get(): DeviceKey {
        key?.let { return it }
        return try {
            load().also { key = it; lastFailure = null }
        } catch (e: VultiException.DeviceKey) {
            lastFailure = e.reason
            throw e
        } catch (e: Exception) {
            lastFailure = e.message ?: e.javaClass.simpleName
            throw VultiException.DeviceKey(lastFailure!!)
        } catch (e: LinkageError) {
            // A native library that does not load (UnsatisfiedLinkError): no key here.
            lastFailure = e.message ?: e.javaClass.simpleName
            throw VultiException.DeviceKey(lastFailure!!)
        }
    }

    /** The key if it has been opened, without trying to open it. */
    val loaded: DeviceKey? get() = key

    override val unavailableReason: String?
        get() = try { get().unavailableReason } catch (e: VultiException.DeviceKey) { e.reason }

    override val publicKey: ByteArray get() = get().publicKey
    override val protection: KeyProtection get() = get().protection
    override fun authorize(windowMs: Long) = get().authorize(windowMs)
    override fun revoke() { key?.revoke() ?: window.revoke() }
    override fun ecdh(peerPublicKey: ByteArray): ByteArray = get().ecdh(peerPublicKey)
}

class LazyIdentityKey(private val load: () -> IdentityKeyProvider) : IdentityKeyProvider {
    @Volatile private var key: IdentityKeyProvider? = null

    @Synchronized private fun get(): IdentityKeyProvider {
        key?.let { return it }
        return try {
            load().also { key = it }
        } catch (e: VultiException) {
            throw e
        } catch (e: Exception) {
            throw VultiException.DeviceKey(e.message ?: e.javaClass.simpleName)
        } catch (e: LinkageError) {
            throw VultiException.DeviceKey(e.message ?: e.javaClass.simpleName)
        }
    }

    override fun publicKey(): ByteArray = get().publicKey()
    override fun sign(message: ByteArray): ByteArray = get().sign(message)
}
