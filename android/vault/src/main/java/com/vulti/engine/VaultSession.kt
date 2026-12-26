// The unlocked vault on this device: entries, pending saves, and every change
// made while unlocked (APP-UI.md "Unlocked: the vault list"). Plain Kotlin.
//
// Thread-safe: every operation holds one lock, because the link thread applies
// deltas while the UI's worker saves edits.
//
// The decoy vault (APP-PROTOCOL.md "The decoy vault"): a session that was given
// the device's decoy slot is the real vault's. After every reconcile it makes
// sure the vault has a decoy, that the decoy slot holds it, and that it shows
// exactly the entries chosen for it (keepDecoy). A session without that slot is
// the decoy vault's own. It looks and behaves like a real vault, so it has a
// decoy state too (a record naming no vault), and "Show in decoy" changes its
// ids there like anywhere; but none of the upkeep runs: no createDecoy, no
// openDecoy, no mirror, no write to any other slot.
package com.vulti.engine

import uniffi.vulti_ffi.*
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList

fun nowSeconds(): Long = System.currentTimeMillis() / 1000

fun newEntryId(): String = ByteArray(16).also { SecureRandom().nextBytes(it) }.let(::hex)

class LockedException : ProtocolException("locked")

class VaultSession(
    private val vault: Vault,
    private val log: VaultLog,
    private val unlocked: UnlockedVault,
    /** This vault's slot: where the log is saved, and its name while unlocked. */
    val slot: Slot,
    /** The device's blob store: where this vault's files are (APP-PROTOCOL.md "Files"). */
    private val blobs: BlobStore,
    /**
     * The device's decoy slot, held while the real vault is unlocked; null when
     * this session is the decoy vault's. Set from how the vault was found
     * ([Located]), never from its contents.
     */
    val decoySlot: Slot?,
    private val clock: () -> Long = ::nowSeconds,
    /**
     * Where the main vault's activity box is (SPEC.md 6.19): read at every
     * reconcile when it changed; the real vault also tells it the decoy's key.
     * Null: no activity is kept beyond what the log already holds.
     */
    private val activity: Vaults? = null,
    /**
     * The home whose slot this vault was opened from, for a session that
     * keeps no [activity] (the emergency key's): so it is known as that
     * home's open vault all the same (a fill outside the app, Send code,
     * automatic sync).
     */
    private val of: Vaults? = null,
) {
    /** The home this vault is in (APP-PROTOCOL.md "Homes"); 0 when it was opened outside one. */
    val home: Int get() = (activity ?: of)?.home ?: homeHint
    /** For a session opened outside a home: the home it was opened in, said by the app. */
    @Volatile var homeHint: Int = 0
    /** The files of that home, as the session was opened from them. */
    internal val homeVaults: Vaults? get() = activity ?: of

    interface Listener {
        /** New list contents (after every reconcile). Called on the thread that made the change. */
        fun onContents(contents: VaultContents) {}
        /** The vault is about to lock; [contents] is what it holds, for the last time. */
        fun onLocking(contents: VaultContents) {}
        /** This device's log changed (summary differs from before the operation): tell the link. */
        fun onLogChanged() {}
        /** The vault's co-signers changed. */
        fun onCosigners() {}
        /** A missing blob arrived: its file is on this device now. */
        fun onBlobStored(id: String) {}
    }

    private val lock = Any()
    val listeners = CopyOnWriteArrayList<Listener>()

    @Volatile var contents: VaultContents = VaultContents(emptyList(), emptyList(), 0u, 0u)
        private set(value) {
            field = value
            LabelChoices.inUse = value.entries.mapNotNull { e ->
                e.label.takeIf { it.isNotEmpty() && !e.deleted && e.file == null && e.item == null }
            }.distinct()
        }
    @Volatile var isLocked = false
        private set
    /**
     * False until the first reconcile. The first reconcile waits for the peer's
     * initial delta, so that this device's own locked saves are judged against
     * the whole vault (otherwise a locked change to an existing login would be
     * accepted as a second entry instead of becoming a pending save).
     */
    @Volatile var ready = false
        private set

    /** The unlocked vault is the decoy vault. In memory only: never store, log or show it, and no screen may differ by it. */
    val isDecoy: Boolean get() = decoySlot == null

    /** For a link with device [host] of this vault. */
    internal fun cosignHelp(host: Int): CosignLinkHelp? {
        val a = activity ?: return null
        val st = slot.state ?: return null
        if (isDecoy || host == st.deviceId || host > 3 || host !in st.roster.keys || !a.isHomeVault(vaultBytes)) return null
        return CosignLinkHelp(KeyShare.fromBytes(st.share), st.deviceId, host, unlocked) { a.keepCosigner(it); cosignersChanged() }
    }

    /** The main vault, open, and not its decoy: where its co-signers are kept. */
    private val book: Vaults? get() = activity?.takeIf { !isDecoy && it.isHomeVault(vaultBytes) }

    /** What a linked device is told of the co-signers; null with nothing to tell. */
    internal fun cosignNews(): JsonObject? = book?.mainRoster()?.let { CosignerEntry.news(it.cosigners, unlocked) }

    /** A linked device's [cosignNews]: the newer records win, and the other links hear of a change. */
    internal fun hearCosigners(m: JsonObject) {
        val b = book ?: return
        val heard = CosignerEntry.heard(m, unlocked)
        if (heard.isNotEmpty() && b.changeCosigners { CosignerEntry.merge(it, heard) }) cosignersChanged()
    }

    /** Proof to a linked device that this vault is open ([CosignLinkHelp.request]). */
    internal fun cosignProof(request: ByteArray): ByteArray = unlocked.cosignProof(request)

    /** Co-signer [id]'s piece of every split code, by entry id, naming no site; null when they cannot be made. */
    internal fun cosignerPieces(id: Int): List<Map<String, Any?>>? = try {
        unlocked.cosignerPieces(contents.entries, id.toUByte()).map { mapOf("entry" to it.entryId, "totp" to codePieceJson(it.piece)) }
    } catch (e: Exception) { null }

    /** A co-signer was added or removed: every linked device hears of it. */
    fun cosignersChanged() { listeners.forEach { it.onCosigners() } }

    // The decoy vault as this (real) session holds it open, to write what it shows. Gone at lock.
    private var decoyBytes: ByteArray? = null
    private var decoyVault: Vault? = null
    private var decoyLog: VaultLog? = null
    private var decoyKey: UnlockedVault? = null

    private fun now(): ULong = clock().toULong()

    /** Reconcile and, in the real vault, keep the decoy up to date. Call with [lock] held. */
    private fun reconcile(): VaultContents {
        // What is waiting goes in first, so one reconcile reads it with the rest.
        keepActivity()
        var c = unlocked.reconcile(vault, log, now())
        val d = decoySlot ?: return ownState(c)
        return keepDecoy(d, c)
    }

    /**
     * In the decoy vault: its own decoy state, saved once, so that the list
     * has the same controls as in a real vault. It names no vault (empty
     * bytes) and nothing is ever made from it.
     */
    private fun ownState(c: VaultContents): VaultContents {
        if (c.decoy != null) return c
        val t = now()
        val record = try {
            unlocked.sealEntry(vault, decoyEntry(DecoyState(ByteArray(0), emptyList(), t, t)))
        } catch (e: VultiException) {
            return c
        }
        log.add(record)
        return unlocked.reconcile(vault, log, now())
    }

    /**
     * "Keeping the decoy up to date", after every reconcile of the real vault
     * (so at unlock after the first one, which with a link is after the peer's
     * first delta, and after every change). Returns the contents to show.
     */
    private fun keepDecoy(d: Slot, first: VaultContents): VaultContents {
        var c = first
        // 1. A vault with no decoy yet (from before the feature, or two phones unlocking before
        //    the Mac's record reached them) gets one: the one the Mac sent at setup if this
        //    device holds it, else a new one. Saved like an edited entry, so the link sends `changed`.
        if (c.decoy == null) {
            // Trouble with the decoy must never stand in the way of the real vault.
            val record = try {
                val t = now()
                val bytes = heldDecoy(d) ?: unlocked.createDecoy(KeyShare.fromBytes(slot.state!!.share)).toBytes()
                unlocked.sealEntry(vault, decoyEntry(DecoyState(bytes, emptyList(), t, t)))
            } catch (e: VultiException) {
                return c
            }
            log.add(record)
            c = unlocked.reconcile(vault, log, now())
        }
        val state = c.decoy ?: return c
        try {
            // 2. The decoy slot holds that decoy vault, with the real vault's share, roster and names.
            if (decoyKey == null || decoyBytes?.contentEquals(state.vault) != true) {
                val v = Vault.fromBytes(state.vault)
                val k = unlocked.openDecoy(v) // fails for a vault that is not this vault's decoy
                dropDecoy()
                decoyBytes = state.vault; decoyVault = v; decoyKey = k
            }
            val real = slot.state!!
            var held = d.state
            if (held == null || !held.vault.contentEquals(state.vault)) {
                held = VaultState(real.share, real.roster, state.vault, VaultLog().toBytes(), real.names, addrs = real.addrs, tcs = real.tcs,
                    backup = held?.backup, prev = real.prev, tcsAt = real.tcsAt, autoBackup = held?.autoBackup)
                d.save(held)
                decoyLog = null
            } else if (held.names != real.names || held.tcs != real.tcs || held.tcsAt != real.tcsAt) {
                // The same device names, so "Finding <device>" reads the same for either vault; the same tailcat addresses.
                held = held.with(names = real.names, tcs = real.tcs, tcsAt = real.tcsAt)
                d.save(held)
            }
            val dlog = decoyLog ?: VaultLog.fromBytes(held.log).also { decoyLog = it }
            // 3. It shows exactly the entries chosen for it (logins and items), and with "Use retired
            //    logins as decoy" every retired login, in use there. Files are never in the decoy.
            val shown = decoyCopies(c.entries, state)
            // The same devices and sync times as here: the decoy looks like any vault.
            val wanted = shown + c.devices.map { deviceEntry(it) }
            var decoyChanged = decoyKey!!.mirror(decoyVault!!, dlog, wanted, now())
            // 4. Its activity: as many records as here, of the same size, with what it may show;
            //    and what happened in it comes here. Only when something it is made from changed.
            val what = (listOf(hex(state.vault)) + c.activity.map { it.id } +
                shown.map { "${it.id} ${it.host} ${it.username} ${it.password}" }).joinToString("\n")
            if (what != decoyActivityDone) {
                val r = unlocked.keepDecoyActivity(vault, log, decoyVault!!, dlog, me, shown, now())
                decoyChanged = decoyChanged || r.decoyChanged
                // The box learns the decoy's key and logins, so the decoy sees the locked Gets
                // it may see (main vault only; written only when that changes). On [worker]:
                // when the decoy changed it seals every cell's second half again.
                val a = activity
                if (a != null && a.isHomeVault(real.vault)) {
                    val dv = decoyVault!!
                    worker.execute {
                        try { a.changeActivity { box -> unlocked.setActivityDecoy(box, dv, shown) } } catch (e: Exception) {}
                    }
                }
                decoyActivityDone = what
                if (r.realChanged) c = unlocked.reconcile(vault, log, now())
            }
            if (decoyChanged) d.saveLog(dlog.toBytes())
        } catch (e: VultiException) {
        } catch (e: ProtocolException) {
        }
        return c
    }

    // ------------------------------------------------------------- activity
    // SPEC.md 6.19: this device's record of what happened, in the log so it
    // syncs; what happened while locked comes from the activity box.

    private val me: UByte get() = slot.state!!.deviceId.toUByte()

    /**
     * [entries] as device [device] (a roster id; this device by default)
     * holds them in its quick store: each one-time code replaced by that
     * device's piece (SPEC.md 6.23). For a quick store or a device package
     * only, never the vault. If the pieces cannot be made, no codes at all.
     */
    fun codePieces(entries: List<Entry>, device: Int = me.toInt()): List<Entry> = try {
        unlocked.codePieces(entries, device.toUByte())
    } catch (e: Exception) {
        entries.map { e -> if (e.totp?.alone == false) e.copy(totp = null) else e }
    }
    /** Events waiting for the next reconcile. Under [lock]. */
    private val pendingActivity = ArrayList<ActivityEvent>()
    /** The activity box as last read: it is opened again only when it changed. */
    private var boxRead: ByteArray? = null
    /** What the decoy's activity was last kept for ([keepDecoy] step 4). */
    private var decoyActivityDone: String? = null

    /** Something that happened while unlocked: into this device's activity record at the next reconcile. */
    fun note(kind: String, name: String = "", count: Int = 0, site: String = "", at: ULong = now()) {
        synchronized(lock) { if (!isLocked) pendingActivity += activityEvent(kind, site, name, count.toUInt(), at) }
    }

    /** [note], written now rather than at whatever changes the vault next (nothing may); [at] for what happened earlier. */
    fun noteNow(kind: String, name: String = "", count: Int = 0, site: String = "", at: ULong = now()) {
        note(kind, name, count, site, at)
        try { mutate {} } catch (e: LockedException) {} catch (e: VultiException) {} catch (e: ProtocolException) {}
    }

    /**
     * Writes what is waiting. When the box changed since it was last read
     * (at unlock, or a browser fill meanwhile), it is opened on [worker],
     * away from the link and the lock: that is one key operation per cell.
     * The box itself is never changed here, so a real and a decoy unlock
     * leave it the same. True if the log changed. Call with [lock] held.
     */
    private fun keepActivity(): Boolean {
        val bytes = activity?.activityBytes()
        if (bytes != null && !bytes.contentEquals(boxRead)) {
            boxRead = bytes
            val id = me
            worker.execute { readBox(bytes, id) }
        }
        if (pendingActivity.isEmpty()) return false
        val events = ArrayList(pendingActivity)
        pendingActivity.clear()
        return try { unlocked.addActivity(vault, log, me, events, now()) } catch (e: VultiException) { false }
    }

    /**
     * What the box holds that this vault can read (on [worker]): logins used
     * while locked ([USED]) into Recent, the rest into the log. [id]: the
     * device whose box it is.
     */
    private fun readBox(bytes: ByteArray, id: UByte) {
        val events = try {
            ActivityBox.fromBytes(bytes).use { unlocked.openActivityBox(it, id) }
        } catch (e: Exception) {
            return // locked meanwhile, or not a box
        }
        if (events.isEmpty()) return
        // Alternate sites first (SPEC.md 6.32): never shown as activity either.
        for (a in events) if (a.kind == ALT_SITE) {
            val parts = a.site.split(' ')
            if (parts.size == 2) addAltSite(parts[0], a.name, parts[1])
        }
        val (uses, rest) = events.filter { it.kind != ALT_SITE }.partition { it.kind == USED }
        if (uses.isNotEmpty()) takeUsed(uses)
        if (rest.isEmpty()) return
        synchronized(lock) {
            if (isLocked) return
            pendingActivity += rest
        }
        try { mutate {} } catch (e: LockedException) {} catch (e: VultiException) {} catch (e: ProtocolException) {}
    }

    /**
     * A login filled on a site it is not saved for ([site], [username]):
     * [alt] joins its alternate sites (SPEC.md 6.32). How many logins changed.
     */
    fun addAltSite(site: String, username: String, alt: String): Int {
        val changed = synchronized(lock) {
            if (isLocked) return 0
            loginsFor(contents.entries, site, username).mapNotNull { addingAltSite(it, alt, now()) }
        }
        if (changed.isEmpty()) return 0
        return try {
            mutate { changed.forEach { log.add(unlocked.sealEntry(vault, it)) } }
            changed.size
        } catch (e: LockedException) { 0 } catch (e: VultiException) { 0 } catch (e: ProtocolException) { 0 }
    }

    /** Logins used while locked, on this device or another ([USED] events: site and username), into Recent. */
    private fun takeUsed(uses: List<ActivityEvent>) {
        val at = synchronized(lock) {
            if (isLocked) return
            val out = HashMap<String, Long>()
            for (u in uses) {
                val key = siteKey(u.site) ?: continue
                contents.entries.filter { !it.deleted && it.retiredAt == 0uL && it.username == u.name && it.password.isNotEmpty() && siteKey(it.host) == key }
                    .forEach { e -> if ((out[e.id] ?: 0L) < u.at.toLong()) out[e.id] = u.at.toLong() }
            }
            out
        }
        if (at.isEmpty()) return
        try { noteUsedAt(at); shareRecent() } catch (e: Exception) {}
    }

    /** Other devices' boxes as last read (a hash), by device id: each is opened again only when it changed. Under [lock]. */
    private val peerBoxRead = HashMap<Int, ByteArray>()

    /**
     * Another device's activity box, as a session passed it while that
     * device was locked (APP-PROTOCOL "Activity while locked"): what it
     * holds goes into this vault now, as if that device had unlocked, and
     * shows again once only when it does (events are kept once by id).
     */
    fun takeActivityBox(bytes: ByteArray, device: Int) {
        val id = synchronized(lock) {
            if (isLocked || !ready || device !in 1..255 || device == me.toInt()) return
            val h = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            if (peerBoxRead[device]?.contentEquals(h) == true) return
            peerBoxRead[device] = h
            device.toUByte()
        }
        try { worker.execute { readBox(bytes, id) } } catch (e: java.util.concurrent.RejectedExecutionException) {}
    }

    /** Opens the activity box, one task at a time. Stopped at lock. */
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "vault-activity").apply { isDaemon = true } }

    /** The decoy vault already in the decoy slot, if it is this vault's (the Mac sent it at setup). */
    private fun heldDecoy(d: Slot): ByteArray? {
        val bytes = d.state?.vault ?: return null
        return try { unlocked.openDecoy(Vault.fromBytes(bytes)).destroy(); bytes } catch (e: VultiException) { null }
    }

    private fun dropDecoy() {
        decoyKey?.destroy()
        decoyKey = null; decoyVault = null; decoyLog = null; decoyBytes = null
    }

    /** Run [body], reconcile, persist, notify. Returns true if the log's summary changed. */
    private fun mutate(body: () -> Unit): Boolean {
        val (changed, c) = synchronized(lock) {
            if (isLocked) throw LockedException()
            val before = log.summary()
            body()
            val c = reconcile()
            slot.saveLog(log.toBytes())
            // Files deleted on any device: their blobs go from this one.
            c.goneBlobs.forEach { blobs.delete(it) }
            contents = c
            ready = true
            !before.contentEquals(log.summary()) to c
        }
        listeners.forEach { it.onContents(c) }
        if (changed) listeners.forEach { it.onLogChanged() }
        return changed
    }

    /**
     * With a link the list still shows at once: what this device holds, read
     * from a copy of the log, so nothing is accepted or saved before the
     * peer's first delta (see [ready]).
     */
    fun preview() {
        val c = synchronized(lock) {
            if (ready || isLocked) return
            try { unlocked.reconcile(vault, VaultLog.fromBytes(log.toBytes()), now()) } catch (_: Exception) { return }
                .also { contents = it }
        }
        listeners.forEach { it.onContents(c) }
    }

    /** Reconcile if that has not happened yet (no initial delta came, e.g. the link dropped). */
    fun ensureReady() {
        if (ready || isLocked) return
        try { mutate {} } catch (_: LockedException) {}
    }

    /**
     * "+": new entry with quick = true by default and createdAt = now.
     * [loginUrl]: the login page (SPEC.md 6.20), already through `normalizeLoginUrl`.
     */
    fun add(host: String, username: String, password: String, notes: String, quick: Boolean = true,
            totp: Totp? = null, loginUrl: String? = null, secondFactor: SecondFactor? = null, label: String = ""): Entry {
        val t = now()
        val e = Entry(newEntryId(), host, username, password, notes, quick, t, t, false, totp = totp, loginUrl = loginUrl,
            secondFactor = secondFactor, label = label)
        mutate { log.add(unlocked.sealEntry(vault, e)) }
        return e
    }

    /**
     * Import (APP-UI.md "Importing passwords"): every entry in one change, so
     * one reconcile, one save of the log and one `changed` for the lot. The
     * entries are new (their own ids, `createdAt` set by the importer).
     */
    fun addAll(entries: List<Entry>) {
        if (entries.isEmpty()) return
        mutate { entries.forEach { log.add(unlocked.sealEntry(vault, it)) } }
    }

    /**
     * Edit keeps id and createdAt. A changed password goes into the login's password history.
     * The login page stays as it is unless [loginUrl] is given (null removes it); the label unless [label] is given.
     */
    fun edit(old: Entry, host: String, username: String, password: String, notes: String, quick: Boolean,
             totp: Totp? = null, loginUrl: String? = old.loginUrl, secondFactor: SecondFactor? = old.secondFactor,
             label: String = old.label, altHosts: List<String> = old.altHosts): Entry {
        val t = now()
        // Its alternate sites (SPEC.md 6.32) stay unless [altHosts] is given; never the (new) site itself.
        val alt = uniffi.vulti_ffi.cleanAltHosts(host, altHosts)
        val e = withPasswordHistory(old, old.copy(host = host, username = username, password = password, notes = notes, quick = quick,
            totp = totp, loginUrl = loginUrl, secondFactor = secondFactor, label = label, altHosts = alt,
            updatedAt = maxOf(t, old.updatedAt + 1u), deleted = false), t)
        mutate { log.add(unlocked.sealEntry(vault, e)) }
        return e
    }

    /** Retire [old] now, or restore it ([retired] false) (SPEC.md 6.28). Nothing else changes. */
    fun setRetired(old: Entry, retired: Boolean): Entry {
        val t = now()
        val e = old.copy(retiredAt = if (retired) t else 0u, updatedAt = maxOf(t, old.updatedAt + 1u))
        mutate { log.add(unlocked.sealEntry(vault, e)) }
        return e
    }

    /** A login's second factor, set or cleared (SPEC.md 6.28). Nothing else changes. */
    fun setSecondFactor(old: Entry, f: SecondFactor?): Entry {
        val t = now()
        val e = old.copy(secondFactor = f, updatedAt = maxOf(t, old.updatedAt + 1u))
        mutate { log.add(unlocked.sealEntry(vault, e)) }
        return e
    }

    /** A login's label (`loginLabels`, "" for none), set or cleared. Nothing else changes. */
    fun setLabel(old: Entry, label: String): Entry {
        val t = now()
        // As typed: a built-in's name gives the built-in; too long is refused.
        val clean = uniffi.vulti_ffi.cleanLabel(label) ?: throw ProtocolException(shown("a label is 24 characters at most"))
        val e = old.copy(label = clean, updatedAt = maxOf(t, old.updatedAt + 1u))
        mutate { log.add(unlocked.sealEntry(vault, e)) }
        return e
    }

    /**
     * The deletion marker keeps `file`, so every device learns which blob to drop; an item's fields go.
     * A card's or ID's photos (`itemPhotos`) are deleted with it, in the same change.
     */
    fun delete(old: Entry) {
        val photos = old.item?.let { item -> itemPhotos(item).mapNotNull { id -> entry(id)?.takeIf { it.file != null && !it.deleted } } }
            ?: emptyList()
        mutate { (photos + old).forEach { log.add(unlocked.sealEntry(vault, deletion(it))) } }
    }

    private fun deletion(old: Entry): Entry = old.copy(host = "", username = "", password = "", notes = "", quick = false, item = null,
        updatedAt = maxOf(now(), old.updatedAt + 1u), deleted = true)

    // ------------------------------------------------------------- items

    /** "+", Card / ID / Wi-Fi / Secure note / SSH key (unlocked only): a new item entry. */
    fun addItem(kind: String, title: String, fields: Map<String, String>, notes: String, folder: String = ""): Entry {
        val e = Items.newEntry(kind, title, fields, notes, now(), folder)
        mutate { log.add(unlocked.sealEntry(vault, e)) }
        return e
    }

    /** Edit of an item: title, the kind's fields and notes; unknown fields are kept. */
    fun editItem(old: Entry, title: String, fields: Map<String, String>, notes: String): Entry {
        if (old.item == null) throw ProtocolException("not an item")
        val e = Items.edited(old, title, fields, notes, now())
        mutate { log.add(unlocked.sealEntry(vault, e)) }
        return e
    }

    /**
     * Save from a card's or ID's form with its photos (APP-UI.md "Scan card and
     * Scan ID"): each of [photos] (already cleaned JPEGs, PhotoPrep) becomes a
     * photo file entry labelled as core `photo_label` says ("AJ Driver's licence NT photo") in the folder "Scans",
     * saved before the item; the item's `photos` lists [keep] (ids it had and
     * still has) then the new ones; a photo it had and not in [keep] is
     * deleted. [old] null adds a new item of [kind].
     */
    fun saveItem(old: Entry?, kind: String, title: String, fields: Map<String, String>, notes: String,
                 keep: List<String>, photos: List<ByteArray>): Entry {
        if (old != null && old.item == null) throw ProtocolException("not an item")
        val clean = fields - Items.PHOTOS
        val label = uniffi.vulti_ffi.itemPhotoLabel(Item(old?.item?.kind ?: kind, title.trim(), clean.filterValues { it.isNotEmpty() }))
        val at = System.currentTimeMillis()
        val added = mutableListOf<Entry>()
        try {
            photos.forEachIndexed { i, jpeg -> added += addFile(label, PhotoClean.name(at, i), PhotoClean.MIME, jpeg, "", Items.SCANS) }
            val base = if (old != null) Items.edited(old, title, clean, notes, now()) else Items.newEntry(kind, title, clean, notes, now())
            val e = base.copy(item = itemWithPhotos(base.item!!, keep + added.map { it.id }))
            val had = old?.item?.let { itemPhotos(it) } ?: emptyList()
            val gone = had.filter { it !in keep }.mapNotNull { id -> entry(id)?.takeIf { it.file != null && !it.deleted } }
            mutate {
                log.add(unlocked.sealEntry(vault, e))
                gone.forEach { log.add(unlocked.sealEntry(vault, deletion(it))) }
            }
            return e
        } catch (t: Throwable) {
            // No item names them: they would only be clutter in Scans.
            if (added.isNotEmpty()) try { mutate { added.forEach { log.add(unlocked.sealEntry(vault, deletion(it))) } } } catch (_: Throwable) {}
            throw t
        }
    }

    // ------------------------------------------------------------- files

    /**
     * "+", File: the blob is in the blob store before the entry is in the log,
     * so a linked device that asks for it can have it. Throws [VultiException]
     * for a file over `maxFileSize()`. [folder]: the folder it goes in ("" for the top).
     */
    fun addFile(label: String, name: String, mime: String, bytes: ByteArray, notes: String, folder: String = ""): Entry {
        if (isLocked) throw LockedException()
        val sealed = sealFile(bytes)
        if (!blobs.write(sealed.blobId, sealed.blob)) throw ProtocolException("blob not stored")
        val t = now()
        val file = FileRef(label.trim().ifEmpty { defaultLabel(name) }, name, mime, bytes.size.toULong(), sealed.blobId, sealed.key,
            folderPath(folder))
        val e = Entry(newEntryId(), "", "", "", notes, false, t, t, false, file)
        try {
            mutate { log.add(unlocked.sealEntry(vault, e)) }
        } catch (t: Throwable) {
            blobs.delete(sealed.blobId) // no entry names it: nothing would ever remove it
            throw t
        }
        return e
    }

    /** Edit of a file: the label and the notes only. The blob, name, size and key never change. */
    fun editFile(old: Entry, label: String, notes: String): Entry {
        val file = old.file ?: throw ProtocolException("not a file")
        val e = old.copy(notes = notes, file = file.copy(label = label.trim().ifEmpty { file.label }),
            updatedAt = maxOf(now(), old.updatedAt + 1u), deleted = false)
        mutate { log.add(unlocked.sealEntry(vault, e)) }
        return e
    }

    /**
     * Files and notes with a new folder (FileTree.movedFiles, Move to): every
     * one in one change, so one reconcile and one save of the log. Only the
     * folder changes.
     */
    fun moveFiles(moved: List<Entry>) {
        if (moved.isEmpty()) return
        val t = now()
        mutate {
            for (m in moved) {
                val old = contents.entries.firstOrNull { it.id == m.id && !it.deleted } ?: continue
                val was = FileTree.folder(old) ?: continue
                val folder = folderPath(FileTree.folder(m).orEmpty())
                if (folder == was) continue
                log.add(unlocked.sealEntry(vault, FileTree.placed(old, folder).copy(updatedAt = maxOf(t, old.updatedAt + 1u))))
            }
        }
    }

    /** True when the entry's blob is on this device ("On this device"). */
    fun hasFile(e: Entry): Boolean = e.file?.let { blobs.has(it.blob) } == true

    /** The decrypted file, or null when its blob is not on this device yet. */
    fun readFile(e: Entry): ByteArray? {
        if (isLocked) throw LockedException()
        val file = e.file ?: return null
        return openFile(file, blobs.read(file.blob) ?: return null)
    }

    /** Blob ids of live entries whose blob is not on this device: what to ask a linked device for. */
    fun missingBlobs(): List<String> = contents.blobs.filter { !blobs.has(it) }

    /** Blob ids of live entries that are on this device (the detail's "On this device"). */
    fun heldBlobs(): Set<String> = contents.blobs.filter { blobs.has(it) }.toSet()

    /** The blob to send to a linked device that asked for [id], or null: not held. */
    fun blobFor(id: String): ByteArray? = blobs.read(id)

    /**
     * A blob received over the link. Kept only if a live entry still names it
     * and it is that blob (`fileBlobId`). Returns true when it was stored.
     */
    fun storeBlob(id: String, blob: ByteArray): Boolean {
        val stored = synchronized(lock) {
            !isLocked && id in contents.blobs && blobs.write(id, blob)
        }
        if (stored) listeners.forEach { it.onBlobStored(id) }
        return stored
    }

    /**
     * [e] sealed as a proposal, as a locked device seals one (`Vault.sealEntry`),
     * then reconciled: it becomes a pending save at once. The agent's
     * rotation (SPEC.md 6.22) holds a new password this way before any site
     * sees it. Returns the contents after.
     */
    fun propose(e: Entry): VaultContents {
        mutate { log.add(vault.sealEntry(e)) }
        return contents
    }

    fun resolve(pending: PendingSave, resolution: SaveResolution) {
        mutate { unlocked.resolve(vault, log, pending.record, resolution, now()) }
    }

    fun entry(id: String): Entry? = contents.entries.firstOrNull { it.id == id }

    // ------------------------------------------------------------- decoy

    /**
     * Ids of what the decoy vault shows: the entries marked "Show in decoy" and,
     * with [decoyRetired], every retired login.
     */
    fun decoyIds(): Set<String> = contents.decoy?.shown?.toSet() ?: emptySet()

    /** Settings, "Use retired logins as decoy" (SPEC.md 6.12). */
    fun decoyRetired(): Boolean = contents.decoy?.retired == true

    /**
     * "Use retired logins as decoy": saved in the decoy record like the marks,
     * so it syncs and every device's decoy shows the same. Returns true if it changed.
     */
    fun setDecoyRetired(on: Boolean): Boolean = mutate {
        val old = contents.decoy ?: throw ProtocolException("not ready")
        if (old.retired != on) {
            val next = old.copy(retired = on, updatedAt = maxOf(now(), old.updatedAt + 1u))
            log.add(unlocked.sealEntry(vault, decoyEntry(next)))
            pendingActivity += activityEvent("decoy", "", "", decoyCopies(contents.entries, next).size.toUInt(), now())
        }
    }

    /**
     * "Show in decoy" / Add to decoy / Remove from decoy: the set of ids is
     * saved in the vault like an edited entry, so it syncs; in the real vault
     * the reconcile that follows copies the login into the decoy vault or
     * takes it out. In the decoy vault the same call changes only its own
     * state. Not for files. Returns true if the set changed.
     */
    fun setInDecoy(e: Entry, on: Boolean): Boolean {
        if (e.file != null) throw ProtocolException("a file cannot be in the decoy")
        return mutate {
            val old = contents.decoy ?: throw ProtocolException("not ready")
            val ids = if (on) (old.ids + e.id).distinct() else old.ids - e.id
            if (ids != old.ids) {
                val next = old.copy(ids = ids, updatedAt = maxOf(now(), old.updatedAt + 1u))
                log.add(unlocked.sealEntry(vault, decoyEntry(next)))
                pendingActivity += activityEvent("decoy", "", "", decoyCopies(contents.entries, next).size.toUInt(), now())
            }
        }
    }

    // ------------------------------------------------------------- devices

    /**
     * After a sync: device [me]'s record of its name, last sync and watermark
     * (the newest change this vault holds, which a device that just synced
     * with it holds too), in the vault so the other devices see it and count
     * what it misses (SPEC.md 6.37). At most every 5 minutes, or every minute
     * while the watermark grows: the write is itself a change the link syncs,
     * and must not keep it busy. [atS] is Unix seconds. Returns true if it
     * wrote one.
     */
    fun noteSynced(me: Int, name: String, atS: Long): Boolean {
        val old = contents.devices.firstOrNull { it.id.toInt() == me }
        val mark = contents.watermark
        if (old != null && old.name == name && atS.toULong() < old.syncedAt + 300u &&
            (mark <= old.watermark || atS.toULong() < old.syncedAt + 60u)) return false
        return mutate {
            val t = maxOf(atS.toULong(), (old?.syncedAt ?: 0u) + 1u)
            log.add(unlocked.sealEntry(vault, deviceEntry(DeviceSeen(me.toUByte(), name, t, maxOf(mark, contents.watermark)))))
        }
    }

    // ------------------------------------------------------------- sharing
    // APP-PROTOCOL.md "Sharing": the vault's SharedState, stored in its log as
    // `sharedEntry(state)`. The decoy vault has one of its own, in its own log,
    // and every call here works there the same way.

    /** What this vault shares and with whom; a vault that never shared shares nothing. */
    fun sharedState(): SharedState = contents.shared ?: SharedState(false, emptyList(), emptyList(), 0u, 0u)

    /**
     * The members, or null while they are not known: before the first reconcile ([ready]), and once the
     * vault is locked. A lock empties [contents] at any moment, so [isLocked] is read after them. Only
     * this may decide that a device is a member no more, since one told so deletes what it was given.
     */
    fun membersNow(): List<SharedMember>? = if (!ready) null else sharedState().members.takeIf { !isLocked }

    /**
     * Whether the owner removed member [id] (`memberRemoved`): only then is it told so. A member not
     * known here may be new, with this device yet to hear of it. False while the members are not known.
     */
    fun wasRemoved(id: String): Boolean {
        if (id.isEmpty() || !ready) return false
        val removed = memberRemoved(sharedState(), id)
        return removed && !isLocked
    }

    /** What member [memberId] gets (`memberShare`): its own choice if it has one, else the default. */
    fun sharedState(memberId: String): SharedState = memberShare(sharedState(), memberId)

    /** What anyone gets: the default and every member's own choice, each entry once. */
    private fun anyShared(entries: List<Entry>): List<Entry> {
        val s = sharedState()
        val seen = HashSet<String>()
        return (listOf(s) + s.members.filter { it.own }.map { memberShare(s, it.id) })
            .flatMap { sharedLogins(it, entries) }.filter { seen.add(it.id) }
    }

    /**
     * The shared logins that have a one-time code, as (host, username): what a member may ask for (SPEC.md 6.30).
     * [memberId]: what that member gets; null: what anyone gets.
     */
    fun sharedCodeLogins(memberId: String? = null): List<Pair<String, String>> =
        (if (memberId == null) anyShared(contents.entries) else sharedLogins(sharedState(memberId), contents.entries))
            .filter { it.ownerCode }.map { it.host to it.username }

    /** The code of the shared login a member's ask names ([codeLoginAsked]), or null: none, or it could be several. */
    fun codeAsked(host: String, username: String): Totp? {
        val id = codeLoginAsked(anyShared(contents.entries).filter { it.ownerCode }, host, username) { it.host to it.username }?.id ?: return null
        return contents.entries.firstOrNull { it.id == id && !it.deleted }?.totp?.takeIf { it.piece.toInt() == 0 && !it.fixed }
    }

    /** Ids of what members get, of any kind: always `sharedLogins`. */
    fun sharedIds(): Set<String> = sharedLogins(sharedState(), contents.entries).map { it.id }.toSet()

    /**
     * "Files for a member": the blob [id] for a member, only while unlocked,
     * only if it is in `sharedBlobs` of the state and entries now, and only
     * if this device holds it. Null: `blob_none`.
     */
    fun memberBlob(id: String, memberId: String): ByteArray? {
        val shared = synchronized(lock) {
            if (isLocked) return null
            val c = contents
            sharedBlobsOf?.takeIf { it.first === c && it.second == memberId }?.third
                ?: sharedBlobs(sharedState(memberId), c.entries).toSet().also { sharedBlobsOf = Triple(c, memberId, it) }
        }
        return if (id in shared) blobs.read(id) else null
    }
    /** `sharedBlobs` of the contents and member it was made for: a member asks for up to 64 at a time. */
    private var sharedBlobsOf: Triple<VaultContents, String, Set<String>>? = null

    /**
     * The shared files' blobs this device holds, by id: what the shared
     * folder gets for an account on this computer. Empty while locked.
     */
    fun heldSharedBlobs(memberId: String): List<String> {
        val ids = synchronized(lock) { if (isLocked) return emptyList() else sharedBlobs(sharedState(memberId), contents.entries) }
        return ids.filter { blobs.has(it) }
    }

    /**
     * `sharedDigest` of what members get now: the same value [sealShare]
     * records as a member's `synced`. Equal: that member is up to date.
     */
    fun currentSharedDigest(memberId: String): String = synchronized(lock) { sharedDigest(sharedState(memberId), contents.entries) }

    /** [currentSharedDigest] of every member, by id: each compared with that member's `synced`. */
    fun memberDigests(): Map<String, String> = synchronized(lock) {
        val c = contents
        sharedState().members.associate { it.id to sharedDigest(sharedState(it.id), c.entries) }
    }

    /**
     * Save a changed state like an edited entry (`updatedAt = max(now, old + 1)`);
     * a vault that never shared gets one with `createdAt = now`. Call inside [mutate].
     */
    private fun saveShared(next: (SharedState) -> SharedState?) {
        val old = contents.shared
        val t = now()
        val changed = next(old ?: SharedState(false, emptyList(), emptyList(), t, t)) ?: return
        val at = maxOf(t, (old?.updatedAt ?: 0u) + 1u)
        log.add(unlocked.sealEntry(vault, sharedEntry(changed.copy(updatedAt = at))))
    }

    /**
     * Share / Stop sharing, the "Shared" switch. `ids` may name entries that do
     * not exist; it is never pruned. Any entry `shareableKinds` names: a
     * login, note, card, ID, Wi-Fi network, SSH key or file. Not a photo kept
     * with a card or an ID, a login without a password, or a retired entry.
     */
    fun setShared(e: Entry, on: Boolean, memberId: String? = null): Boolean {
        if (on && e.id !in shareableKinds(contents.entries)) throw ProtocolException("cannot be shared")
        return mutate {
            saveShareFor(memberId) { s ->
                val ids = if (on) (s.ids + e.id).distinct() else s.ids - e.id
                if (ids == s.ids) null else s.copy(ids = ids)
            }
        }
    }

    /** The Logins switch: `all`. */
    fun setShareAll(on: Boolean): Boolean = setShareKind("login", on)

    /**
     * A kind's switch in the Sharing pane: `all` for "login", else the kind's
     * string in `kinds`. `ids` is never touched, so the entries chosen one by
     * one are shared again once the switch is off.
     */
    fun setShareKind(kind: String, on: Boolean, memberId: String? = null): Boolean = mutate {
        saveShareFor(memberId) { s ->
            if (kind == "login") { if (s.all == on) null else s.copy(all = on) }
            else (if (on) (s.kinds + kind).distinct() else s.kinds - kind).let { kinds -> if (kinds == s.kinds) null else s.copy(kinds = kinds) }
        }
    }

    /** Everything: Logins and the six other kinds on, or all of them off. Strings in `kinds` that are none of the six stay. */
    fun setShareEverything(on: Boolean, memberId: String? = null): Boolean = mutate {
        saveShareFor(memberId) { s ->
            val kinds = if (on) (s.kinds + Sharing.WHOLE).distinct() else s.kinds - Sharing.WHOLE.toSet()
            if (s.all == on && kinds == s.kinds) null else s.copy(all = on, kinds = kinds)
        }
    }

    /** A member's "Same as everyone else" off ([on]): its own choice, starting as the default; on: the default again. */
    fun setOwnChoice(memberId: String, on: Boolean): Boolean = mutate {
        saveShared { s -> shareOwnChoice(s, memberId, on).takeIf { it != s } }
    }

    /**
     * [saveShared] on what member [memberId] gets (`memberShare`), written back as its own choice
     * (`setMemberShare`, which gives it one if it had none). Null: the default.
     */
    private fun saveShareFor(memberId: String?, next: (SharedState) -> SharedState?) {
        if (memberId == null) return saveShared(next)
        saveShared { s -> next(memberShare(s, memberId))?.let { setMemberShare(s, memberId, it) } }
    }

    /** A new phone after Share: a member with the same identity is replaced. Members of every kind stay otherwise. */
    fun addMember(m: SharedMember): Boolean = mutate {
        saveShared { s -> s.copy(members = s.members.filter { m.identity.isEmpty() || !Pins.same(it.identity, m.identity) } + m) }
        pendingActivity += activityEvent("shared", "", m.name, 0u, now())
    }

    /** A member's device made a new quick key (the same device identity): only its key changes. */
    fun updateMemberKey(id: String, key: ByteArray): Boolean = mutate {
        saveShared { s -> if (s.members.none { it.id == id }) null else s.copy(members = s.members.map { if (it.id == id) it.copy(key = key) else it }) }
    }

    /** Remove, in Settings, Sharing: a phone or a Mac account. */
    fun removeMember(id: String): Boolean = mutate {
        sharedState().members.firstOrNull { it.id == id }?.let { pendingActivity += activityEvent("unshared", "", it.name, 0u, now()) }
        saveShared { s -> if (s.members.none { it.id == id }) null else s.copy(members = s.members.filter { it.id != id }) }
    }

    /**
     * "The owner taking in a member's saves": each one into the log and,
     * unless `all`, its accepted id into `ids`; then one reconcile. A new
     * login becomes an entry that is shared at once; a change to a shared
     * login is a pending save. A save the log refuses, one over
     * [MAX_SHARE_SAVE] bytes, or one that would change a login that is not
     * shared ([UnlockedVault.memberSaveAllowed]) is not taken.
     */
    fun takeIn(saves: List<ByteArray>, from: String = "", memberId: String = ""): Boolean {
        if (saves.isEmpty()) return false
        return mutate {
            val now = contents
            val theirs = if (memberId.isEmpty()) sharedState() else sharedState(memberId)
            val added = saves.take(MAX_SHARE_SAVES).filter { s ->
                s.size <= MAX_SHARE_SAVE && unlocked.memberSaveAllowed(s, now.entries, theirs) &&
                    try { log.add(s); true } catch (e: VultiException) { false }
            }
            if (added.isNotEmpty()) pendingActivity += activityEvent("saves_taken", "", from, added.size.toUInt(), now())
            // Shared with that member: its own choice if it has one, else the default (`shareMemberSaves`).
            if (added.isNotEmpty()) saveShared { s ->
                shareMemberSaves(s, memberId, added.map { unlocked.acceptedIdOf(it) }).takeIf { it != s }
            }
        }
    }

    /**
     * Members' saves a locked device kept for them (APP-PROTOCOL.md "A member, while locked"), as
     * (member id, save): each member's as if it had brought them itself, so for the logins it gets and
     * no others. A removed member's are dropped: the locked device had not heard. A member not known
     * here may be new; its saves go by the default.
     */
    fun takeInCarried(saves: List<Pair<String, ByteArray>>) {
        saves.groupBy({ it.first }, { it.second }).forEach { (id, theirs) ->
            if (wasRemoved(id)) return@forEach
            val m = sharedState().members.firstOrNull { it.id == id }
            takeIn(theirs, from = m?.name ?: "", memberId = m?.id ?: "")
        }
    }

    /**
     * Automatic sync, a locked device's `device_hello` (APP-PROTOCOL.md "A
     * locked device of the vault"): its inbox items join the log as at an
     * unlock (`VaultLog.add`, then one reconcile). Only items marked with this
     * vault count; an item the log refuses is dropped. Returns how many joined.
     */
    fun takeInInbox(items: List<ByteArray>): Int {
        val mark = Vaults.inboxMark(vaultBytes)
        val saves = items.take(MAX_SHARE_SAVES).filter { it.size > mark.size && mark.indices.all { i -> it[i] == mark[i] } }
            .map { it.copyOfRange(mark.size, it.size) }.filter { it.size <= MAX_SHARE_SAVE }
        if (saves.isEmpty()) return 0
        var added = 0
        mutate { saves.forEach { s -> try { log.add(s); added++ } catch (e: VultiException) {} } }
        return added
    }

    /**
     * What [member] receives: this vault's public bytes, its roster, the
     * shared logins, and `seq` = now, sealed to the member's device key.
     * [after]: the `seq` the member says it holds; the package is newer
     * than that too, so an unlock within the same second still counts.
     */
    fun sharePackage(member: SharedMember, from: String, after: Long = 0): ByteArray = sealShare(member, from, after).bytes

    /**
     * A sealed package with its `seq` and the `sharedDigest` it was built from (a member's `synced`, a Mac member's `sent`),
     * and [blobs]: `sharedBlobs` of the same state and entries (`share_package`'s `blobs`).
     */
    class SealedShare(val bytes: ByteArray, val seq: Long, val digest: String, val version: Long = 0, val blobs: List<String> = emptyList())

    /**
     * [sharePackage], and what the owner records about it: both from the same
     * state and entries. [ownKey]: this device's quick key, public half; with
     * the main vault's other devices it heard, the package's `noteKeys`, so
     * the member's locked saves carry their details to a locked owner device.
     */
    fun sealShare(member: SharedMember, from: String, after: Long = 0, ownKey: ByteArray? = null): SealedShare {
        val (full, entries, version) = synchronized(lock) {
            if (isLocked) throw LockedException()
            Triple(sharedState(), contents.entries, log.version())
        }
        val state = memberShare(full, member.id)
        val roster = slot.state!!.roster.map { (id, key) -> id.toUByte() to key }.toMap()
        val seq = maxOf(clock(), after + 1)
        // A bot on Ask first (SPEC.md 6.33): its ask-first logins without password or notes, in `askFirst`.
        val given = memberLogins(full, entries, member.id, clock().toULong(), rangesNow())
        val pkg = SharePackage(vaultBytes, roster, from, member.id, seq.toULong(), given.logins, version, noteKeys(ownKey), given.askFirst)
        return SealedShare(sealSharePackage(member.key, pkg), seq, sharedDigest(state, entries), version.toLong(), sharedBlobs(state, entries))
    }

    // ------------------------------------------------------------- Ask first (SPEC.md 6.33)

    /**
     * The breach check's replies by prefix (`Health`), for the health lines
     * of a bot's ask-first logins; none: breaches are not counted. Set by the
     * app while the breach check is on (memory only).
     */
    @Volatile var breachRanges: () -> Map<String, String> = { emptyMap() }

    private fun rangesNow(): Map<String, String> = try { breachRanges() } catch (_: Exception) { emptyMap() }

    /**
     * What member [memberId] gets now (`memberLogins`): [MemberLogins.logins]
     * whole, and for a bot on Ask first its ask-first logins, each with its
     * health line. Unlocked only.
     */
    fun memberLoginsNow(memberId: String): MemberLogins {
        val (full, entries) = synchronized(lock) {
            if (isLocked) throw LockedException()
            sharedState() to contents.entries
        }
        return memberLogins(full, entries, memberId, clock().toULong(), rangesNow())
    }

    /**
     * A bot's **Logins: Ask first** ([on]) or **Always available**. Only for
     * a member that joined with vulti-agent (`agent`). True if it saved.
     */
    fun setAskFirst(memberId: String, on: Boolean): Boolean = mutate {
        saveShared { s ->
            val m = s.members.firstOrNull { it.id == memberId && it.agent } ?: return@saveShared null
            if (m.ask == on) null else s.copy(members = s.members.map { if (it.id == memberId) it.copy(ask = on) else it })
        }
    }

    /** Under Ask first, the login [entryId] stays whole in the bot's package ([on]: `openIds`), or is ask first again. */
    fun setAlwaysAvailable(memberId: String, entryId: String, on: Boolean): Boolean = mutate {
        saveShared { s ->
            val m = s.members.firstOrNull { it.id == memberId && it.agent } ?: return@saveShared null
            val ids = if (on) (m.openIds + entryId).distinct() else m.openIds - entryId
            if (ids == m.openIds) null else s.copy(members = s.members.map { if (it.id == memberId) it.copy(openIds = ids) else it })
        }
    }

    /** What the owner allowed bot [memberId], kept in the sharing record: every device of the owner knows it, after a restart too. */
    fun saveGrant(memberId: String, g: uniffi.vulti_ffi.MemberGrant): Boolean = mutate {
        saveShared { s ->
            val m = s.members.firstOrNull { it.id == memberId && it.agent } ?: return@saveShared null
            if (m.grants.any { it.id == g.id }) null
            else s.copy(members = s.members.map { if (it.id == memberId) it.copy(grants = it.grants + g) else it })
        }
    }

    /** End access: grant [id] is over, for every device of the owner. */
    fun endGrant(id: String): Boolean = mutate {
        saveShared { s ->
            if (s.members.none { m -> m.grants.any { it.id == id && !it.ended } }) null
            else s.copy(members = s.members.map { m -> m.copy(grants = m.grants.map { if (it.id == id) it.copy(ended = true) else it }) })
        }
    }

    /** What bot [memberId]'s running grants give now (`runningGrants`): the vault's values, so with passwords. */
    fun runningGrants(memberId: String): List<uniffi.vulti_ffi.LoginGrant> = synchronized(lock) {
        uniffi.vulti_ffi.runningGrants(sharedState(), contents.entries, memberId, clock().toULong())
    }

    /**
     * What a member's package is made from, as one string: [currentSharedDigest]
     * and, for a bot, its Ask first choices (`ask`, `openIds`), which change
     * its package and not the digest. Compared between packages on one session.
     */
    fun packageSig(memberId: String): String = synchronized(lock) {
        val m = sharedState().members.firstOrNull { it.id == memberId }
        sharedDigest(sharedState(memberId), contents.entries) +
            (if (m != null && m.agent) "|${m.ask}|${m.openIds.sorted().joinToString(",")}" else "")
    }

    /** This device's quick key and the main vault's other devices' (at most [Vaults.MAX_PEERS]); none on failure. */
    private fun noteKeys(ownKey: ByteArray?): List<ByteArray> = try {
        val peers = activity?.takeIf { it.isHomeVault(vaultBytes) }?.peerKeys().orEmpty()
        (listOfNotNull(ownKey?.takeIf(Vaults::isDeviceKey)) + peers).distinctBy { hex(it) }.take(Vaults.MAX_PEERS)
    } catch (_: Exception) { emptyList() }

    /**
     * A member's tracking (`lastSeen`, `synced`, `sent`, `sentSeq`), as
     * [change] makes it from what every device recorded. Written to this
     * device's own status record (`shareStatusEntry`), never the sharing
     * record, so it cannot undo a change to what is shared made on another
     * device that has not reached this one yet. Saved only when one of them
     * really changes; a member that is gone meanwhile is left alone. True if
     * it saved.
     */
    fun trackMember(id: String, change: (SharedMember) -> SharedMember): Boolean {
        fun status(): Entry? {
            val old = sharedState().members.firstOrNull { it.id == id } ?: return null
            val new = change(old)
            if (new.lastSeen == old.lastSeen && new.synced == old.synced && new.sent == old.sent && new.sentSeq == old.sentSeq &&
                new.syncedVersion == old.syncedVersion) return null
            val mine = contents.shareStatus.firstOrNull { it.device == me }
            val t = now()
            val at = maxOf(t, (mine?.updatedAt ?: 0u) + 1u)
            val members = (mine?.members.orEmpty().filter { it.member != id } +
                MemberStatus(id, new.lastSeen, new.synced, new.sent, new.sentSeq, new.syncedVersion)).sortedBy { it.member }
            return shareStatusEntry(ShareStatus(me, members, mine?.createdAt ?: t, at))
        }
        // No reconcile when nothing changes: a caller that runs after every reconcile would never stop.
        if (synchronized(lock) { isLocked || status() == null }) return false
        return mutate { status()?.let { log.add(unlocked.sealEntry(vault, it)) } }
    }

    // ------------------------------------------------------------- export (Backup.kt)

    /** Files a backup would hold (Settings' "Include files"): how many, and their bytes. */
    fun backupFiles(): Pair<Int, Long> {
        val live = contents.blobs.toSet()
        val held = contents.entries.mapNotNull { it.file }.filter { it.blob in live && blobs.has(it.blob) }.associate { it.blob to it.size.toLong() }
        return held.size to held.values.sum()
    }

    /**
     * Writes this vault's encrypted backup to [out]: the sealed header, then
     * each blob of a live file that this device holds, one at a time.
     * [withFiles] false leaves every blob out (the files' entries stay).
     */
    fun writeBackup(out: java.io.OutputStream, withFiles: Boolean): BackupMade {
        val (ids, missing) = if (withFiles) contents.blobs.partition { blobs.has(it) } else emptyList<String>() to emptyList()
        // Sizes first, so the header can list them; then the blobs again to write them.
        val list = ids.mapNotNull { id -> blobs.read(id)?.let { backupBlob(id, it.size) } }
        val head = synchronized(lock) {
            if (isLocked) throw LockedException()
            // Version 2: the share gives the vault's threshold key, for Restore on a new device (SPEC.md 6.27).
            val share = KeyShare.fromBytes(slot.state?.share ?: throw LockedException())
            try { unlocked.backupHeader(vault, share, log, list, withFiles, now()) } finally { share.destroy() }
        }
        out.write(head)
        var total = head.size.toLong()
        for (b in list) {
            val blob = blobs.read(b.id)?.takeIf { it.size.toULong() == b.size } ?: throw BackupException(BackupText.CHANGED)
            out.write(blob)
            total += blob.size
        }
        out.flush()
        return BackupMade(total, list.size, missing.size + (ids.size - list.size))
    }

    /**
     * Restores the backup in [input] (SPEC.md 6.17): its log is merged like a
     * peer's delta and reconciled, so nothing newer is overwritten and a
     * delete made since stands. A backup of another vault, or a changed one,
     * throws before anything changes. Then each blob is read and kept if it
     * is the blob its id names and a live file here still lacks it.
     */
    fun restoreBackup(input: java.io.InputStream): BackupRestore {
        val pre = input.readExactly(backupPreambleLength().toInt()) ?: throw BackupException(BackupText.NOT_BACKUP)
        val length = backupHeaderLength(pre)
        val head = input.readExactly(length.toInt()) ?: throw BackupException(BackupText.NOT_BACKUP)
        val opened = synchronized(lock) {
            if (isLocked) throw LockedException()
            unlocked.openBackup(vault, pre + head)
        }
        val had = contents.entries.map { it.id }.toSet()
        try {
            mutate { log.apply(vault, opened.log.deltaFor(log.summary())) }
        } finally {
            opened.log.destroy()
        }
        val added = contents.entries.count { it.id !in had }
        var files = 0
        for (b in opened.blobs) {
            val blob = input.readExactly(b.size.toInt())?.takeIf { fileBlobId(it) == b.id } ?: throw BackupException(BackupText.CUT_SHORT)
            if (!blobs.has(b.id) && storeBlob(b.id, blob)) files++
        }
        return BackupRestore(opened.createdAt.toLong(), opened.withFiles, added, files)
    }

    /** Every login as CSV (plain text: Title, URL, Username, Password, Notes, OTPAuth). */
    fun loginsCsv(): ByteArray = uniffi.vulti_ffi.loginsCsv(contents.entries).toByteArray(Charsets.UTF_8)

    // ------------------------------------------------------------- sync

    fun summary(): ByteArray = synchronized(lock) { log.summary() }

    /** What this log holds, small, under a new salt (APP-PROTOCOL.md "Sketches"). */
    fun sketch(): ByteArray = synchronized(lock) { log.sketch() }

    /** The whole log in 32 bytes: the same on two devices that hold the same. */
    fun fingerprint(): ByteArray = synchronized(lock) { log.fingerprint() }

    /** The other side's sketch: the delta parts that answer it. From here on [pushParts] knows what [link]'s other end has, as after [answerSummary]. */
    fun answerSketch(theirSketch: ByteArray, link: Any): List<ByteArray> = synchronized(lock) {
        val parts = log.deltaPartsForSketch(theirSketch, DELTA_PART.toULong())
        pushed[link] = log.summary()
        parts
    }

    /**
     * How many of [ids] this log neither holds nor knows retired: what is
     * still to come from the device whose summary listed them.
     */
    fun lacking(ids: Set<String>): Int {
        val mine = Json.parse(String(summary(), Charsets.UTF_8)) as? Map<*, *> ?: return ids.size
        val have = HashSet<String>()
        for (key in listOf("records", "retired")) (mine[key] as? List<*>).orEmpty().filterIsInstance<String>().forEach { have.add(it) }
        return ids.count { it !in have }
    }

    /**
     * By link: a summary of what the device at its other end has of this log,
     * as far as this device knows (what it said it had, what it was sent,
     * what it sent). With it a change here goes out as a delta at once, with
     * no summary asked for or sent again. Guarded by [lock].
     */
    private val pushed = HashMap<Any, ByteArray>()

    /** The other side's `summary`: the delta parts that answer it. From here on [pushParts] knows what [link]'s other end has. */
    fun answerSummary(theirSummary: ByteArray, link: Any): List<ByteArray> = synchronized(lock) {
        val parts = log.deltaPartsFor(theirSummary, DELTA_PART.toULong())
        pushed[link] = log.summary()
        parts
    }

    /**
     * This log changed: what [link]'s other end lacks, as delta parts to send
     * as they are (none when it lacks nothing). Null when it is not known yet
     * what the other end has: it says so first thing on every link.
     */
    fun pushParts(link: Any): List<ByteArray>? = synchronized(lock) {
        val sent = pushed[link] ?: return null
        val now = log.summary()
        if (now.contentEquals(sent)) return emptyList()
        log.deltaPartsFor(sent, DELTA_PART.toULong()).also { pushed[link] = now }
    }

    /** [link] has ended. */
    fun endPush(link: Any) { synchronized(lock) { pushed.remove(link) } }

    /** [base] and every id that is in [new] and not in [old] (three summaries: `{"records":[...],"retired":[...]}`). */
    internal fun summaryAdding(base: ByteArray, new: ByteArray, old: ByteArray): ByteArray {
        fun ids(b: ByteArray, key: String): List<String> =
            ((Json.parse(String(b, Charsets.UTF_8)) as? Map<*, *>)?.get(key) as? List<*>).orEmpty().filterIsInstance<String>()
        val out = LinkedHashMap<String, Any?>()
        for (key in listOf("records", "retired")) {
            val all = java.util.TreeSet(ids(base, key))
            val was = ids(old, key).toHashSet()
            for (id in ids(new, key)) if (id !in was) all.add(id)
            out[key] = all.toList()
        }
        return Json.write(out).toByteArray(Charsets.UTF_8)
    }

    fun deltaFor(theirSummary: ByteArray): ByteArray = synchronized(lock) { log.deltaFor(theirSummary) }
    // The vault key passed as an argument is not kept alive by the binding as a method call's receiver is:
    // under [lock], so that lock() cannot free it meanwhile (a use after free that aborts the process).

    /** The quick tier's key memo of the last session, if [sealed] is this vault's ([QuickKeyMemo.open]). */
    fun openQuickMemo(devicePublic: ByteArray, sealed: ByteArray): QuickKeyMemo = synchronized(lock) {
        if (isLocked) throw LockedException()
        QuickKeyMemo.open(unlocked, devicePublic, sealed)
    }

    /** [memo] sealed to this vault for the device's disk. */
    fun sealQuickMemo(memo: QuickKeyMemo, devicePublic: ByteArray): ByteArray = synchronized(lock) {
        if (isLocked) throw LockedException()
        memo.seal(unlocked, devicePublic)
    }

    /** The same, cut to fit link frames (base64 adds a third). */
    fun deltaPartsFor(theirSummary: ByteArray): List<ByteArray> =
        synchronized(lock) { log.deltaPartsFor(theirSummary, DELTA_PART.toULong()) }

    /**
     * A peer's delta: apply, reconcile, save, refresh. Returns true when the
     * reconcile itself changed the log (so `changed` must be sent); records
     * that only arrived from the peer do not count.
     */
    fun applyDelta(delta: ByteArray, from: Any? = null): Boolean {
        takeDelta(delta, from)
        return settle()
    }

    /**
     * A peer's delta into the log, and no more: [settle] reconciles and saves.
     * A link takes each part of a big sync as it lands, so a connection cut
     * part way keeps what came (the next one's summary says so), and settles
     * once the parts stop coming, not after each.
     */
    fun takeDelta(delta: ByteArray, from: Any? = null) {
        synchronized(lock) {
            if (isLocked) throw LockedException()
            val start = if (from != null && pushed.containsKey(from)) log.summary() else null
            log.apply(vault, delta)
            val after = log.summary()
            // What that device just sent, it has: never pushed back to it.
            if (from != null && start != null && !start.contentEquals(after)) {
                pushed[from]?.let { pushed[from] = summaryAdding(it, after, start) }
            }
        }
    }

    /**
     * Reconcile, save, refresh, after [takeDelta]. Returns true when the
     * reconcile itself changed the log (so `changed` must be sent).
     */
    fun settle(): Boolean {
        val (changed, c) = synchronized(lock) {
            if (isLocked) throw LockedException()
            val before = log.summary()
            val c = reconcile()
            slot.saveLog(log.toBytes())
            // Files deleted on any device: their blobs go from this one.
            c.goneBlobs.forEach { blobs.delete(it) }
            contents = c
            ready = true
            !before.contentEquals(log.summary()) to c
        }
        listeners.forEach { it.onContents(c) }
        return changed
    }

    /**
     * Records from a locked device of the vault (APP-PROTOCOL "Records while
     * locked"): applied as a link's delta is, and then, since they came from
     * outside every link, the links are told the log changed.
     */
    fun applyRecords(delta: ByteArray) {
        val before = synchronized(lock) { log.summary() }
        applyDelta(delta)
        val changed = synchronized(lock) { !before.contentEquals(log.summary()) }
        if (changed) listeners.forEach { it.onLogChanged() }
    }

    /** `Vault.toBytes()`: which vault this is (compared with the main vault's). */
    val vaultBytes: ByteArray get() = slot.state!!.vault

    /**
     * Recent (APP-UI.md "Long lists"): entry id to when its detail was last
     * opened, here (at once) or on any other device of the vault (synced in
     * the vault, `VaultContents.recent`).
     */
    val recent: Map<String, Long> get() {
        if (isLocked) return emptyMap()
        val m = HashMap(slot.recent())
        for (u in contents.recent) { val t = u.usedAt.toLong(); if ((m[u.id] ?: 0L) < t) m[u.id] = t }
        return m
    }

    /**
     * An entry's detail opened: it goes to the top of Recent here at once
     * (written with the next save, or at lock). [shareRecent] then tells the
     * vault's other devices.
     */
    fun noteUsed(id: String): Map<String, Long> = if (isLocked) emptyMap() else slot.noteUsed(id, clock())

    /**
     * Each opened entry's last use before this open (0: none known), for the
     * detail's "Last used" (APP-UI.md "Entry detail"). Call as its detail
     * opens, before [noteUsed]; coming back within a minute (from Edit) keeps
     * what it showed.
     */
    fun notePreviousUse(id: String) {
        if (isLocked) return
        val before = lastUsed(id)
        if (!usedBefore.containsKey(id) || (before ?: 0L) + 60 < clock()) usedBefore[id] = before ?: 0L
    }
    val usedBefore: MutableMap<String, Long> = java.util.concurrent.ConcurrentHashMap()

    /** Logins used while locked (entry id to when), into Recent where later than what it has. */
    fun noteUsedAt(used: Map<String, Long>): Map<String, Long> = if (isLocked || used.isEmpty()) recent else slot.mergeUsed(used)

    /** This device's Recent as it last wrote its record, and that record's time. */
    @Volatile private var sharedUses: List<RecentUse>? = null
    @Volatile private var sharedAt: ULong = 0u

    /**
     * This device's Recent into the vault, as its own record (`recentEntry`),
     * so every device of the vault lists the same: after an open, after the
     * logins used while locked are taken in, and after each reconcile (an
     * unlock). Only when it has a use the vault's Recent lacks or orders
     * otherwise, and not what it last wrote, so it writes nothing most times. Off the main
     * thread; true if it wrote.
     */
    fun shareRecent(): Boolean {
        if (isLocked || !ready) return false
        val mine = slot.recent()
        if (mine.isEmpty()) return false
        val me = slot.state?.deviceId ?: return false
        val at = maxOf(now(), sharedAt + 1u)
        // Its use history (SPEC.md 6.28): its own uses, one an hour per entry; null when none is new.
        val history = usesEntry(me.toUByte(), contents.usage, mine.map { RecentUse(it.key, it.value.toULong()) }, at)
        // Its own uses with every use the vault knows of, so the record keeps each entry's last use (`lastUsed`).
        val known = contents.lastUsed.associate { it.id to it.usedAt }
        val all = HashMap(known)
        for ((id, t) in mine) if ((all[id] ?: 0u) < t.toULong()) all[id] = t.toULong()
        val uses = all.entries.sortedWith(compareByDescending<Map.Entry<String, ULong>> { it.value }.thenBy { it.key })
            .take(RECORD_USES_KEPT).map { RecentUse(it.key, it.value) }
        // Uses the vault has only older (or none) of; a reopen of its top login within the hour changes nothing shown.
        val newer = mine.filter { (known[it.key] ?: 0u) < it.value.toULong() }
        val top = contents.recent.firstOrNull()
        val recentToo = uses != sharedUses && newer.isNotEmpty() &&
            !(newer.keys == setOf(top?.id) && newer.values.first().toULong() < top!!.usedAt + REUSE_WRITE_AFTER)
        if (!recentToo && history == null) return false
        return mutate {
            if (recentToo) { log.add(unlocked.sealEntry(vault, recentEntry(me.toUByte(), uses, at))); sharedUses = uses }
            if (history != null) log.add(unlocked.sealEntry(vault, history))
            sharedAt = at
        }
    }

    /**
     * The Inbox's "Recent Activity" while unlocked: the logins used on the vault's other devices
     * in the last 30 days, newest first, each with the device. Read from the open vault.
     */
    fun usedElsewhere(): List<UnsyncedChange> {
        val me = slot.state?.deviceId?.toUByte() ?: return emptyList()
        if (isLocked) return emptyList()
        return newsUsed(contents, nowSeconds() - NewsTag.REACH_S, emptySet(), notBy = me).take(MAX_NEWS_USED)
            .map { UnsyncedChange(it.site, it.username, it.kind, it.at.toLong() * 1000, false, by = it.by) }
    }

    /** What entry [id]'s detail says about its uses (SPEC.md 6.28); null while locked. */
    fun usage(id: String): EntryUsage? = if (isLocked) null else entryUsage(contents.usage, id, now())

    /**
     * When entry [id] was last used (detail opened, login copied or filled),
     * here or on any device of the vault (`VaultContents.lastUsed`); null if
     * never, or not among any device's last 500 uses.
     */
    fun lastUsed(id: String): Long? {
        if (isLocked) return null
        val here = slot.recent()[id]
        val there = contents.lastUsed.firstOrNull { it.id == id }?.usedAt?.toLong()
        return listOfNotNull(here, there).maxOrNull()
    }

    /**
     * Forget the vault key and the slot, and with them the decoy vault's. Recent is written first.
     * [closeSlots] false: the slots stay open for the caller, who closes them (a rename that opens
     * the vault again under its new name, [Vaults.openRenamed]).
     */
    fun lock(closeSlots: Boolean = true) {
        // What the listeners keep from the vault as it is at this moment (the lists for the other devices).
        if (!isLocked) { val c = contents; listeners.forEach { try { it.onLocking(c) } catch (_: Exception) {} } }
        synchronized(lock) {
            if (isLocked) return
            isLocked = true
            try { slot.saveRecent() } catch (e: Exception) {}
            pendingActivity.clear()
            worker.shutdown()
            unlocked.destroy()
            dropDecoy()
            if (closeSlots) {
                slot.close()
                decoySlot?.close()
            }
            contents = VaultContents(emptyList(), emptyList(), 0u, 0u)
        }
    }
}

/**
 * What the decoy vault shows (SPEC.md 6.12): the entries chosen for it and, with
 * "Use retired logins as decoy", every retired login; never a file. Each as a copy
 * that is not retired, since in the decoy it is a login in use. Also what the
 * decoy's quick store holds (Quick) and its activity marks.
 */
internal fun decoyCopies(entries: List<Entry>, state: DecoyState): List<Entry> {
    val ids = state.ids.toSet()
    return entries.filter { !it.deleted && it.file == null && (it.id in ids || (state.retired && it.retiredAt != 0uL)) }
        .map { if (it.retiredAt == 0uL) it else it.copy(retiredAt = 0uL) }
}
