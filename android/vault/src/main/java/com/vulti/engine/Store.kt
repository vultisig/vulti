// What a device keeps on disk, as seen by the engine. Plain Kotlin.
package com.vulti.engine

/** Public material kept after setup (the key share is stored separately, encrypted). */
class VaultState(
    val deviceId: Int,
    /** Identity keys (X9.63) by device id 1, 2, 3. */
    val roster: Map<Int, ByteArray>,
    /** `Vault.toBytes()`. */
    val vault: ByteArray,
    /** `VaultLog.toBytes()`. */
    val log: ByteArray,
) {
    /** Pinned identity keys of the two other devices, sorted by id. */
    fun others(): List<ByteArray> = roster.filterKeys { it != deviceId }.toSortedMap().values.toList()

    /** Device id whose identity key is [key], or null. */
    fun idOf(key: ByteArray): Int? = roster.entries.firstOrNull { it.value.contentEquals(key) }?.key
}

interface VaultStore {
    fun load(): VaultState?
    /** SECRET: `KeyShare.toBytes()`. */
    fun loadKeyShare(): ByteArray
    /** Persist everything from a completed setup; load() sees all or nothing. */
    fun saveSetup(state: VaultState, keyShare: ByteArray)
    fun saveLog(log: ByteArray)
    /** `QuickStore.toBytes()` (opaque ciphertext), or null if there is none yet. */
    fun loadQuick(): ByteArray?
    fun saveQuick(bytes: ByteArray)
}

/** A device's own name as sent in `unlock_request` / `partial` and shown as "Linked to <name>". */
fun roleName(deviceId: Int?): String = if (deviceId == 1) "Mac" else "phone"
