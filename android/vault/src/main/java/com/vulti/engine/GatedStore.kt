// A home's files behind a gate (docs/APP-PROTOCOL.md "Homes", "Deleting a
// vault"). When a home is deleted the objects made for it (its sync, its
// quick tier, an engine run) may still be running, and their store names a
// folder that is gone. So every home's store is handed out behind a gate
// that [Homes] shuts, under its lock and after the calls in flight have
// ended, before the folder is removed: from then on that store reads
// nothing and writes nothing. (The second layer: no home folder is ever
// renamed, so a write that got past the gate can only land where the
// removed folder was, never in the other vault's.) Generated from [DeviceStore]: every method of
// it is here (the tests check that none is missing).
package com.vulti.engine

import java.util.concurrent.locks.ReentrantReadWriteLock

/** Shut once, never opened again. A call in flight ends before [shut] returns. */
class StoreGate {
    private val rw = ReentrantReadWriteLock()
    @Volatile var isShut = false
        private set

    fun <T> on(gone: T, body: () -> T): T {
        if (isShut) return gone
        val r = rw.readLock()
        r.lock()
        try { return if (isShut) gone else body() } finally { r.unlock() }
    }

    fun shut() {
        val w = rw.writeLock()
        w.lock()
        try { isShut = true } finally { w.unlock() }
    }
}

/** [under] until [gate] is shut; then nothing is read and nothing is written. */
class GatedStore(val under: DeviceStore, val gate: StoreGate = StoreGate()) : DeviceStore {
    // What the device keeps once is not a home's: it stays.
    override val device: TailcatStore get() = under.device
    override val keepsActivity: Boolean get() = under.keepsActivity
    override fun loadTailcat(): ByteArray? = under.device.loadTailcat()
    override fun saveTailcat(bytes: ByteArray?) = under.device.saveTailcat(bytes)
    override fun hasSlots(): Boolean = gate.on(false) { under.hasSlots() }
    override fun slotNames(): List<String> = gate.on(emptyList()) { under.slotNames() }
    override fun noVaultMark(): Boolean = gate.on(false) { under.noVaultMark() }
    override fun setNoVaultMark(on: Boolean): Unit = gate.on(Unit) { under.setNoVaultMark(on) }
    override fun unopened(): Boolean = gate.on(false) { under.unopened() }
    override fun setUnopened(on: Boolean): Unit = gate.on(Unit) { under.setUnopened(on) }
    override fun hasShared(): Boolean = gate.on(false) { under.hasShared() }
    override fun createSlots(files: Map<String, ByteArray>): Unit = gate.on(Unit) { under.createSlots(files) }
    override fun readSlot(tag: String): ByteArray? = gate.on(null) { under.readSlot(tag) }
    override fun writeSlot(tag: String, blob: ByteArray): Unit = gate.on(Unit) { under.writeSlot(tag, blob) }
    override fun deleteSlot(tag: String): Unit = gate.on(Unit) { under.deleteSlot(tag) }
    override fun deleteAllSlots(): Unit = gate.on(Unit) { under.deleteAllSlots() }
    override fun level(): Unit = gate.on(Unit) { under.level() }
    override fun loadMain(): ByteArray? = gate.on(null) { under.loadMain() }
    override fun saveMain(vault: ByteArray?): Unit = gate.on(Unit) { under.saveMain(vault) }
    override fun loadQuick(): ByteArray? = gate.on(null) { under.loadQuick() }
    override fun saveQuick(bytes: ByteArray?): Unit = gate.on(Unit) { under.saveQuick(bytes) }
    override fun loadQuickMemo(): ByteArray? = gate.on(null) { under.loadQuickMemo() }
    override fun saveQuickMemo(bytes: ByteArray?): Unit = gate.on(Unit) { under.saveQuickMemo(bytes) }
    override fun loadDecoyQuick(): ByteArray? = gate.on(null) { under.loadDecoyQuick() }
    override fun saveDecoyQuick(bytes: ByteArray?): Unit = gate.on(Unit) { under.saveDecoyQuick(bytes) }
    override fun loadUses(): ByteArray? = gate.on(null) { under.loadUses() }
    override fun saveUses(bytes: ByteArray?): Unit = gate.on(Unit) { under.saveUses(bytes) }
    override fun loadLockedRecent(): ByteArray? = gate.on(null) { under.loadLockedRecent() }
    override fun saveLockedRecent(bytes: ByteArray?): Unit = gate.on(Unit) { under.saveLockedRecent(bytes) }
    override fun loadAppLinks(): ByteArray? = gate.on(null) { under.loadAppLinks() }
    override fun saveAppLinks(bytes: ByteArray?): Unit = gate.on(Unit) { under.saveAppLinks(bytes) }
    override fun loadPasskeys(): ByteArray? = gate.on(null) { under.loadPasskeys() }
    override fun savePasskeys(bytes: ByteArray?): Unit = gate.on(Unit) { under.savePasskeys(bytes) }
    override fun inbox(): Map<String, ByteArray> = gate.on(emptyMap()) { under.inbox() }
    override fun addInbox(item: ByteArray): Unit = gate.on(Unit) { under.addInbox(item) }
    override fun removeInbox(id: String): Unit = gate.on(Unit) { under.removeInbox(id) }
    override fun addInbox(item: ByteArray, note: ByteArray?): Unit = gate.on(Unit) { under.addInbox(item, note) }
    override fun inboxNotes(): Map<String, ByteArray> = gate.on(emptyMap()) { under.inboxNotes() }
    override fun inboxTime(id: String): Long = gate.on(0L) { under.inboxTime(id) }
    override fun addInbox(item: ByteArray, note: ByteArray?, meta: ByteArray?): Unit = gate.on(Unit) { under.addInbox(item, note, meta) }
    override fun inboxMeta(): Map<String, ByteArray> = gate.on(emptyMap()) { under.inboxMeta() }
    override fun addInbox(item: ByteArray, note: ByteArray?, meta: ByteArray?, peerNotes: ByteArray?): Unit = gate.on(Unit) { under.addInbox(item, note, meta, peerNotes) }
    override fun inboxPeerNotes(): Map<String, ByteArray> = gate.on(emptyMap()) { under.inboxPeerNotes() }
    override fun loadPeers(): ByteArray? = gate.on(null) { under.loadPeers() }
    override fun savePeers(bytes: ByteArray?): Unit = gate.on(Unit) { under.savePeers(bytes) }
    override fun loadOwnerKeys(): ByteArray? = gate.on(null) { under.loadOwnerKeys() }
    override fun saveOwnerKeys(bytes: ByteArray?): Unit = gate.on(Unit) { under.saveOwnerKeys(bytes) }
    override fun loadInboxDone(): ByteArray? = gate.on(null) { under.loadInboxDone() }
    override fun saveInboxDone(bytes: ByteArray?): Unit = gate.on(Unit) { under.saveInboxDone(bytes) }
    override fun loadMembership(): ByteArray? = gate.on(null) { under.loadMembership() }
    override fun saveMembership(bytes: ByteArray?): Unit = gate.on(Unit) { under.saveMembership(bytes) }
    override fun loadShared(): ByteArray? = gate.on(null) { under.loadShared() }
    override fun saveShared(vault: ByteArray?): Unit = gate.on(Unit) { under.saveShared(vault) }
    override fun loadSharedQuick(): ByteArray? = gate.on(null) { under.loadSharedQuick() }
    override fun saveSharedQuick(bytes: ByteArray?): Unit = gate.on(Unit) { under.saveSharedQuick(bytes) }
    override fun loadPackage(): ByteArray? = gate.on(null) { under.loadPackage() }
    override fun savePackage(bytes: ByteArray?): Unit = gate.on(Unit) { under.savePackage(bytes) }
    override fun loadActivity(): ByteArray? = gate.on(null) { under.loadActivity() }
    override fun saveActivity(bytes: ByteArray?): Unit = gate.on(Unit) { under.saveActivity(bytes) }
    override fun loadMainRoster(): ByteArray? = gate.on(null) { under.loadMainRoster() }
    override fun saveMainRoster(bytes: ByteArray?): Unit = gate.on(Unit) { under.saveMainRoster(bytes) }
    override fun loadMainLog(): ByteArray? = gate.on(null) { under.loadMainLog() }
    override fun saveMainLog(bytes: ByteArray?): Unit = gate.on(Unit) { under.saveMainLog(bytes) }
    override fun loadInboxLog(): ByteArray? = gate.on(null) { under.loadInboxLog() }
    override fun saveInboxLog(bytes: ByteArray?): Unit = gate.on(Unit) { under.saveInboxLog(bytes) }
    override fun loadPeerActivity(): ByteArray? = gate.on(null) { under.loadPeerActivity() }
    override fun savePeerActivity(bytes: ByteArray?): Unit = gate.on(Unit) { under.savePeerActivity(bytes) }
    override fun loadLockedBots(): ByteArray? = gate.on(null) { under.loadLockedBots() }
    override fun saveLockedBots(bytes: ByteArray?): Unit = gate.on(Unit) { under.saveLockedBots(bytes) }
    override fun loadLockedGrants(): ByteArray? = gate.on(null) { under.loadLockedGrants() }
    override fun saveLockedGrants(bytes: ByteArray?): Unit = gate.on(Unit) { under.saveLockedGrants(bytes) }
    override fun loadDevicePackage(): ByteArray? = gate.on(null) { under.loadDevicePackage() }
    override fun saveDevicePackage(bytes: ByteArray?): Unit = gate.on(Unit) { under.saveDevicePackage(bytes) }
    override fun loadWaitingShare(): ByteArray? = gate.on(null) { under.loadWaitingShare() }
    override fun saveWaitingShare(bytes: ByteArray?): Unit = gate.on(Unit) { under.saveWaitingShare(bytes) }
    override fun hasBlob(id: String): Boolean = gate.on(false) { under.hasBlob(id) }
    override fun readBlob(id: String): ByteArray? = gate.on(null) { under.readBlob(id) }
    override fun writeBlob(id: String, blob: ByteArray): Unit = gate.on(Unit) { under.writeBlob(id, blob) }
    override fun deleteBlob(id: String): Unit = gate.on(Unit) { under.deleteBlob(id) }
    override fun deleteAllBlobs(): Unit = gate.on(Unit) { under.deleteAllBlobs() }
    override fun memberBlobs(): List<String> = gate.on(emptyList()) { under.memberBlobs() }
    override fun readMemberBlob(id: String): ByteArray? = gate.on(null) { under.readMemberBlob(id) }
    override fun writeMemberBlob(id: String, blob: ByteArray): Unit = gate.on(Unit) { under.writeMemberBlob(id, blob) }
    override fun deleteMemberBlob(name: String): Unit = gate.on(Unit) { under.deleteMemberBlob(name) }
}
