// What the watch keeps: a co-signer's state, sealed under a keystore key that
// works only while the watch is unlocked (docs/SPEC.md 6.35).
package com.vulti.watch

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.vulti.engine.CosignerSecrets
import java.io.File
import java.io.IOException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Each file: a 12-byte IV, then the ciphertext and tag, bound to the file's name. */
class WatchSecrets(context: Context) : CosignerSecrets {
    private val dir = File(context.noBackupFilesDir, "cosigner").apply { mkdirs() }

    private fun key(make: Boolean): SecretKey? {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        if (!make) return null
        fun new(strongBox: Boolean) = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setUnlockedDeviceRequired(true)
                .setIsStrongBoxBacked(strongBox)
                .build())
            generateKey()
        }
        return try { new(true) } catch (e: Exception) { new(false) }
    }

    override fun accounts(): List<String> = dir.list().orEmpty().filter { !it.endsWith(TMP) }.sorted()

    @Synchronized
    override fun get(account: String): ByteArray? {
        val sealed = File(dir, account).takeIf { it.isFile }?.readBytes() ?: return null
        return try {
            Cipher.getInstance(GCM).run {
                init(Cipher.DECRYPT_MODE, key(false) ?: return null, GCMParameterSpec(128, sealed, 0, 12))
                updateAAD(account.toByteArray())
                doFinal(sealed, 12, sealed.size - 12)
            }
        } catch (e: Exception) { null } // locked
    }

    @Synchronized
    override fun set(account: String, bytes: ByteArray) {
        val sealed = Cipher.getInstance(GCM).run {
            init(Cipher.ENCRYPT_MODE, key(true))
            updateAAD(account.toByteArray())
            iv + doFinal(bytes)
        }
        val tmp = File(dir, account + TMP)
        tmp.writeBytes(sealed)
        if (!tmp.renameTo(File(dir, account))) { tmp.delete(); throw IOException("could not store the co-signer's share") }
    }

    @Synchronized
    override fun delete(account: String) { File(dir, account).delete() }

    private companion object {
        const val ALIAS = "vulti-cosigner"
        const val GCM = "AES/GCM/NoPadding"
        const val TMP = ".tmp"
    }
}
