// App-private storage (noBackupFilesDir; allowBackup=false). Only the key
// share is secret; it is stored encrypted with ShareKey. Everything else
// (roster, vault public bytes, vault log, quick store) is public material or
// opaque ciphertext and stored as plain files.
package com.vulti.app

import android.content.Context
import com.vulti.engine.B64
import com.vulti.engine.Json
import com.vulti.engine.JsonObject
import com.vulti.engine.VaultState
import com.vulti.engine.VaultStore
import com.vulti.engine.obj
import java.io.File

class FileStore(context: Context) : VaultStore {
    private val dir = File(context.noBackupFilesDir, "vulti").apply { mkdirs() }
    // state.json is written last and acts as the commit marker.
    private val stateFile = File(dir, "state.json")
    private val vaultFile = File(dir, "vault.bin")
    private val logFile = File(dir, "log.bin")
    private val shareFile = File(dir, "share.enc")
    private val quickFile = File(dir, "quick.bin")

    private fun write(file: File, bytes: ByteArray) {
        val tmp = File(dir, file.name + ".tmp")
        tmp.outputStream().use { it.write(bytes); it.fd.sync() }
        if (!tmp.renameTo(file)) throw java.io.IOException("rename ${file.name}")
    }

    @Synchronized
    override fun load(): VaultState? {
        if (!stateFile.exists()) return null
        val s = Json.parseObject(stateFile.readText())
        val roster = s.obj("roster").map { (k, v) -> k.toInt() to B64.decode(v as String) }.toMap()
        return VaultState((s["device_id"] as Number).toInt(), roster, vaultFile.readBytes(), logFile.readBytes())
    }

    @Synchronized
    override fun loadKeyShare(): ByteArray = ShareKey.open(shareFile.readBytes())

    @Synchronized
    override fun saveSetup(state: VaultState, keyShare: ByteArray) {
        write(shareFile, ShareKey.seal(keyShare))
        write(vaultFile, state.vault)
        write(logFile, state.log)
        quickFile.delete()
        val json: JsonObject = mapOf(
            "device_id" to state.deviceId,
            "roster" to state.roster.mapKeys { it.key.toString() }.mapValues { B64.encode(it.value) },
        )
        write(stateFile, Json.write(json).toByteArray())
    }

    @Synchronized
    override fun saveLog(log: ByteArray) = write(logFile, log)

    @Synchronized
    override fun loadQuick(): ByteArray? = if (quickFile.exists()) quickFile.readBytes() else null

    @Synchronized
    override fun saveQuick(bytes: ByteArray) = write(quickFile, bytes)

    @Synchronized
    fun deleteQuick() { quickFile.delete() }

    /** Delete vault: key share, vault, log, quick store. */
    @Synchronized
    fun wipe() {
        stateFile.delete()
        dir.deleteRecursively()
        dir.mkdirs()
    }
}
