// The quick tier on one device (APP-UI.md "Locked home"; SPEC.md 6.7): Get
// one site, locked Add, and the rebuild after every unlock / reconcile. It
// belongs to the device's main vault only; without one there is nothing to get.
// Plain Kotlin; the device key comes from the app (AndroidKeyStore) or a test.
//
// Approval rules enforced here, on top of whatever the key enforces:
// - lookup() and saveLocked() each need their own approved() call (one
//   approval = one key operation = one site).
// - rebuild runs only within [authWindowMs] of the last approval, because the
//   key can only be used then; otherwise the store stays "dirty" and is rebuilt
//   at the next approval or the next unlock.
package com.vulti.engine

import uniffi.vulti_ffi.*

class NotApprovedException : ProtocolException("not approved")

/** The site already has one of its excluded passkeys on this device. */
class PasskeyExistsException : ProtocolException("passkey exists")

/** "https://Login.Bank.com:443/x" -> "login.bank.com", or null if it is not a valid site. */
fun siteToHost(input: String): String? {
    var s = input.trim()
    val scheme = s.indexOf("://")
    if (scheme >= 0) s = s.substring(scheme + 3)
    s = s.takeWhile { it != '/' && it != '?' && it != '#' }
    s = s.substringAfterLast('@')
    s = if (s.startsWith("[")) {
        s.substringBefore(']') + "]"
    } else if (s.count { it == ':' } == 1) {
        s.substringBefore(':')
    } else s
    s = s.lowercase().trimEnd('.')
    if (s.isEmpty()) return null
    return try { normalizeHost(s); s } catch (e: VultiException) { null }
}

/**
 * The web address in text shared to Vulti (a browser shares the page's
 * address, some apps a title and then the address): the first https or http
 * address that names a site. Null when there is none.
 */
fun sharedAddress(text: String): String? = text.split(Regex("\\s+"))
    .firstOrNull { (it.startsWith("https://", ignoreCase = true) || it.startsWith("http://", ignoreCase = true)) && siteToHost(it) != null }

/**
 * What Get looks up for what was typed: a bare name as typed ("github",
 * "tax return", which can also name a file), otherwise the site's host.
 * Null when it is neither.
 */
fun getQuery(input: String): String? {
    val t = input.trim()
    if (t.isNotEmpty() && t.none { it in ".:/@?#" }) return t.lowercase()
    return siteToHost(input)
}

/** True for a bare site name ("github"), false for a host ("github.com") or an address. */
fun isBareName(asked: String): Boolean = asked.isNotEmpty() && '.' !in asked && ':' !in asked

/** What Add is prefilled with after "None found": a bare name gets ".com", to be corrected in the form. */
fun fullSite(asked: String): String = if (isBareName(asked)) "$asked.com" else asked

/** Registrable domain, or null for an invalid host. */
/**
 * [entries] with the most recently used first ([recent]: entry id to when),
 * the rest in their order: the order a site's logins take in the quick
 * store, and so in a locked Get (APP-UI.md "Locked home").
 */
fun byRecent(entries: List<Entry>, recent: Map<String, Long>): List<Entry> =
    if (recent.isEmpty()) entries
    else entries.withIndex().sortedWith(compareByDescending<IndexedValue<Entry>> { recent[it.value.id] ?: -1L }.thenBy { it.index }).map { it.value }

fun siteKey(host: String): String? = try { normalizeHost(host) } catch (e: VultiException) { null }

/** A key that allows at most [uses] operations. */
/** The item kinds a locked Get finds besides cards (SPEC.md 6.25). */
private val QUICK_ITEM_KINDS = setOf("identity", "wifi", "note", "ssh")
/** The word each kind is also found by. */
private val KIND_WORDS = mapOf("card" to "card", "identity" to "id", "wifi" to "wifi", "note" to "note", "ssh" to "ssh")

/** The kind of the sealed note that keeps locked uses ([QuickTier.used]). */
private const val LOCKED_RECENT = "locked-recent"
/** The same, for the app links ([QuickTier.linkApp]). */
private const val APP_LINKS = "app-links"
/** Its text is padded to a multiple of this. */
private const val LOCKED_RECENT_PAD = 2048

private class Limited(private val inner: DeviceKeyProvider, private var uses: Int) : DeviceKeyProvider {
    override fun ecdh(peerPublicKey: ByteArray): ByteArray {
        synchronized(this) {
            if (uses <= 0) throw VultiException.DeviceKey("one operation per approval")
            uses--
        }
        return inner.ecdh(peerPublicKey)
    }
}

class QuickTier(
    private val vaults: Vaults,
    private val key: DeviceKeyProvider,
    /** How long after an approval the key can be used (the keystore's validity window). */
    private val authWindowMs: Long,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val clockS: () -> Long = ::nowSeconds,
    /** The rate limit on lookups (GetThrottle.kt); null in tests that do not want one. */
    private val throttle: GetThrottle? = null,
    /**
     * The public half (X9.63) of [key], read without a user check: what a
     * device package and a locked save's unsynced note are sealed to. Null:
     * device packages are never opened and no notes are kept.
     */
    private val publicKey: (() -> ByteArray)? = null,
) {
    /** This device's name, so a login used while locked says which device used it; empty: not said. */
    @Volatile var ownName: () -> String = { "" }

    /** The note kept beside a queued save (never its password), or null when it cannot be made: the save stands without it. */
    private fun unsyncedNote(note: UnsyncedNote): ByteArray? = try {
        publicKey?.let { sealUnsyncedNote(it(), note) }
    } catch (e: Exception) { null }

    /**
     * Queues a locked save with its note, and for the main vault the same
     * note sealed to each of its other devices this device has heard, so a
     * copy they carry lists as it does here (APP-PROTOCOL "Two locked devices");
     * for the shared logins, sealed to each of the owner's devices the last
     * package named, so a locked one that keeps the save lists it too.
     */
    /** [entry]: the save as sealed, when it is a login: the id it will have comes from its site and username (`acceptedSaveId`). */
    private fun queue(vault: ByteArray, sealedEntry: ByteArray, note: UnsyncedNote, blob: String = "", entry: Entry? = null) {
        val peers = try {
            when {
                publicKey != null && vaults.isHomeVault(vault) -> vaults.sealPeerNotes(note)
                vaults.sharedVault()?.contentEquals(vault) == true -> vaults.sealOwnerNotes(note)
                else -> null
            }
        } catch (_: Exception) { null }
        vaults.addToInbox(vault, sealedEntry, unsyncedNote(note), blob, peers, entry)
    }

    /**
     * The locked home's list of unsynced changes: under one approval, each
     * note is opened with the device key. Throws [NotApprovedException]
     * without one.
     */
    fun unsynced(): UnsyncedList {
        synchronized(this) { takeApproval() }
        return unsyncedNow()
    }

    /**
     * The Inbox (docs/APP-UI.md "Inbox"): what arrived from the other
     * devices ([news]) and what waits here for the vault ([unsynced]), both
     * under one approval.
     */
    fun inbox(): Pair<NewsList, UnsyncedList> {
        synchronized(this) { takeApproval() }
        return newsNow() to unsyncedNow()
    }

    private fun unsyncedNow(): UnsyncedList {
        val own = publicKey?.invoke() ?: return vaults.unsynced { null }
        val k = Limited(key, MAX_UNSYNCED_LISTED)
        return vaults.unsynced { sealed -> openUnsyncedNote(k, own, sealed) }
    }

    /**
     * The locked home's "changes from your other devices" (SPEC.md 6.26):
     * the notes an unlocked device sealed to this one, opened under the
     * approval just given. What was used there leaves out the logins this
     * device used itself while locked (its own uses reach the vault's
     * Recent through its activity box, so they come back with the rest).
     */
    fun news(): NewsList {
        synchronized(this) { takeApproval() }
        return newsNow()
    }

    private fun newsNow(): NewsList {
        val sealed = vaults.newsNotes()
        val own = publicKey?.invoke() ?: return NewsList(emptyList(), emptyList(), vaults.news())
        val mine = vaults.useNotes()
        val toldSealed = vaults.newsUses()
        val k = Limited(key, sealed.size + mine.size + toldSealed.size)
        val listed = sealed.mapNotNull { try { openUnsyncedNote(k, own, it) } catch (e: Exception) { null } }
        fun login(site: String, username: String) = (siteKey(site) ?: site.lowercase()) + "\u0000" + username
        // With what the other devices used while locked, told by them: each login once, at its newest use.
        val told = HashMap<String, UnsyncedNote>()
        // A change is listed once, as the change.
        val changed = listed.filter { it.kind != "used" }.map { login(it.site, it.username) }.toSet()
        for (s in toldSealed) {
            val n = try { openUnsyncedNote(k, own, s) } catch (e: Exception) { null } ?: continue
            if (n.kind != "used") continue
            val id = login(n.site, n.username)
            if (id !in changed && (told[id]?.at ?: 0uL) < n.at) told[id] = n
        }
        val keptListed = listed.filter { it.kind != "used" || (told[login(it.site, it.username)]?.at ?: 0uL) <= it.at }
        val have = keptListed.filter { it.kind == "used" }.map { login(it.site, it.username) }.toSet()
        val all = keptListed + told.filterKeys { it !in have }.values
        val notes = all.filter { it.kind != "used" } + all.filter { it.kind == "used" }.sortedByDescending { it.at }.take(RelayUse.LISTED)
        val usedHere = if (notes.none { it.kind == "used" }) emptySet() else
            mine.mapNotNull { try { openUnsyncedNote(k, own, it) } catch (e: Exception) { null } }.map { login(it.site, it.username) }.toSet()
        val rows = notes.map { UnsyncedChange(it.site, it.username, it.kind, it.at.toLong() * 1000, false, by = it.by) }
        val changes = rows.filter { it.kind != "used" }
        return NewsList(changes, rows.filter { it.kind == "used" && login(it.site ?: "", it.username) !in usedHere },
            (vaults.news() - changes.size).coerceAtLeast(0))
    }

    /** A lookup that ran, for the Get limit. */
    private fun counted(found: Boolean) { throttle?.record(found) }

    /** Seconds until a lookup may run; 0 = now. Ask before the user check, so a refused Get never prompts. */
    fun waitSeconds(): Int = throttle?.waitSeconds() ?: 0

    /** The rate limit, before the user check. A refusal goes into the activity box (at most one per 10 minutes). */
    private fun allowed() {
        val wait = waitSeconds()
        if (wait > 0) {
            if (throttle?.shouldLogRefusal() == true) vaults.recordActivity("get_refused", now = clockS())
            throw GetThrottledException(wait)
        }
    }

    /**
     * A lookup that ran, into the activity box (SPEC.md 6.19): [kind] ("get"
     * or "fill") with what it found, or a Get that found nothing, whose site
     * is not kept.
     */
    private fun note(kind: String, site: String, found: List<FoundLogin>) {
        if (found.isEmpty()) vaults.recordActivity("get_none", now = clockS())
        else vaults.recordActivity(kind, site, found = found, now = clockS())
    }

    private var approvedAt = 0L
    /**
     * The key's answers, for [rebuildIfApproved]: the last session's (sealed
     * to the vault on disk) and this one's, so a rebuild asks the key only for
     * new sites. Cleared at lock.
     */
    private var memo = QuickKeyMemo()
    /** The unlocked main vault [memo] was opened for, which seals it again after each rebuild. */
    private var memoSession: VaultSession? = null
    /** A rebuild is running (the first after an import asks the key for every new site). */
    @Volatile var building = false
        private set
    private var approvalUnused = false
    /** What the store was last built from during this unlock; null = not built since unlock. */
    private var built: Pair<List<List<String>>, List<String>>? = null
    /** Entries waiting for a rebuild; null = nothing to do. */
    private var wanted: List<Entry>? = null
    /** The entry ids in Recent for [wanted]: marked in the store, so a locked Get lists them first with the Recent icon. */
    private var wantedRecent: List<String> = emptyList()
    /** The ids of the logins that show in the decoy vault, for [wanted]: the decoy's store holds only these. */
    private var wantedDecoy: Set<String> = emptySet()
    /** [wantedDecoy] as the decoy's store was last built this unlock. */
    private var builtDecoy: Set<String>? = null

    /** Stats for tests: number of rebuilds done. */
    @Volatile var rebuilds = 0
        private set

    val isDirty: Boolean @Synchronized get() = wanted != null

    /** The last rebuild of what is [wanted] needed the key past its window: only then is the user asked. */
    private var keyRefused = false

    /**
     * Dirty, and only an approval brings it up to date (a new site). A sync
     * that came while a rebuild ran leaves the store dirty too, but the next
     * rebuild needs no key: that one is no reason to ask.
     */
    val needsApproval: Boolean @Synchronized get() = wanted != null && keyRefused

    /** The user just passed biometrics / device credential. */
    @Synchronized
    fun approved() {
        approvedAt = clockMs()
        approvalUnused = true
    }

    private fun takeApproval() {
        if (!approvalUnused || clockMs() - approvedAt > authWindowMs) throw NotApprovedException()
        approvalUnused = false
    }

    private fun loadStore(): QuickStore = vaults.loadQuick()?.let { QuickStore.fromBytes(it) } ?: QuickStore()
    private fun loadShared(): QuickStore? = if (vaults.sharedVault() == null) null
        else vaults.loadSharedQuick()?.let { QuickStore.fromBytes(it) }

    /** Every store a lookup searches: this device's own, then what was shared with it. */
    private fun loadAll(): List<Pair<QuickStore, DeviceKeyProvider>> =
        listOfNotNull(loadStore() to key, loadShared()?.let { it to key })

    /** Something to look up: a vault of this device's own, or shared logins. */
    private fun canGet(): Boolean = vaults.hasVault() || vaults.sharedVault() != null

    /**
     * Exact-site Get, for browsers and autofill: a page only ever gets the
     * logins of its own site. One approval, one key operation.
     */
    fun lookup(site: String): List<Credential> {
        val host = siteToHost(site) ?: return emptyList()
        if (!canGet()) return emptyList()
        allowed()
        synchronized(this) { takeApproval() }
        try { loadLockedUses() } catch (e: Exception) {}
        useWaiting()
        val stores = loadAll()
        return recentOrder(stores.flatMap { (store, k) -> store.get(Limited(k, 1), host) }, { host }, { it.username }, { it.recent }, { it.copy(recent = true) }).also { found ->
            counted(found.isNotEmpty())
            note("fill", host, found.map { FoundLogin(host, it.username, it.password) })
        }
    }

    /** The app links as last opened or written, with the sealed note they are: another note (or none) on disk, and they are not these. */
    @Volatile private var appLinks: Pair<ByteArray, List<AppLink>>? = null

    /** The links without the key: null when they are on disk and not opened yet. */
    private fun appLinksKnown(): List<AppLink>? {
        val sealed = vaults.appLinks() ?: return emptyList()
        return appLinks?.takeIf { it.first.contentEquals(sealed) }?.second
    }

    /** The site [app] is linked to ([page]: the site whose page it shows), if the links are open; asks no key. */
    fun appSiteKnown(app: AppCaller, page: String?): String? = appLinksKnown()?.let { AppLinks.siteFor(it, app, page) }

    /**
     * The same under an approval (one key operation the first time; the
     * approval stays for the lookup that follows). Null: not linked.
     */
    fun appSite(app: AppCaller, page: String?): String? {
        appLinksKnown()?.let { return AppLinks.siteFor(it, app, page) }
        val sealed = vaults.appLinks() ?: return null
        val own = publicKey?.invoke() ?: return null
        val links = try {
            openUnsyncedNote(Limited(key, 1), own, sealed).takeIf { it.kind == APP_LINKS }?.let { AppLinks.fromJson(it.username) }.orEmpty()
        } catch (e: VultiException.DeviceKey) { return null } // window passed: next time
        catch (e: Exception) { emptyList() } // not readable: the next link starts them again
        appLinks = sealed to links
        return AppLinks.siteFor(links, app, page)
    }

    /** From now on [app] gets [site]'s logins. Not kept while the links on disk are unread: they would be lost. */
    fun linkApp(app: AppCaller, site: String) {
        val k = siteToHost(site)?.let { siteKey(it) } ?: return
        val own = publicKey?.invoke() ?: return
        synchronized(this) {
            val links = AppLinks.plus(appLinksKnown() ?: return, AppLink(app.packageName, app.signers, k))
            val text = AppLinks.toJson(links)
            val padded = text + " ".repeat((LOCKED_RECENT_PAD - text.length % LOCKED_RECENT_PAD) % LOCKED_RECENT_PAD)
            val sealed = sealUnsyncedNote(own, UnsyncedNote("", padded, APP_LINKS, clockS().toULong()))
            vaults.saveAppLinks(sealed)
            appLinks = sealed to links
        }
    }

    /**
     * "<site> 2FA" on this device, after another device's Get sent its piece
     * of the code ([theirs]): under this device's own approval, its own piece
     * from its own quick store, joined with [theirs]. The whole code is for
     * showing now and is kept in memory only. Null when this device has no
     * piece for that login (a code made since its last unlock). One key
     * operation, like any Get.
     */
    fun codeWith(site: String, username: String, theirs: Totp): Totp? {
        // A card's CVV (SPEC.md 6.24): [site] is the card's title, [username] its holder.
        val host = if (theirs.fixed) null else siteToHost(site) ?: return null
        if (!vaults.hasVault() || theirs.piece.toInt() == 0) return null
        allowed()
        synchronized(this) { takeApproval() }
        useWaiting()
        val mine = if (host == null) {
            loadStore().findWithFiles(Limited(key, 1), site)
                .firstOrNull { it.card != null && it.site == site && it.username == username && it.totp?.fixed == true && it.totp?.piece?.toInt() != 0 }?.totp
        } else loadStore().get(Limited(key, 1), host).firstOrNull { it.username == username && it.totp?.piece?.toInt() != 0 && it.totp != null }?.totp
        counted(mine != null)
        if (mine == null || mine.piece == theirs.piece) return null
        val whole = try { totpJoin(mine, theirs) } catch (e: VultiException) { return null }
        vaults.recordActivity(if (theirs.fixed) "cvv_shown" else "code_shown", host ?: site, now = clockS())
        return whole
    }

    /**
     * Send code for a member's ask (SPEC.md 6.30), locked: under this
     * device's own approval, its code of the login [username] on [site]: its
     * piece, or the whole code when it is kept on one device; with [theirs],
     * the piece another device sent for the ask, the two joined. Null: none
     * here, or it cannot be told from another login of that site. One key
     * operation.
     */
    fun codeForAsk(site: String, username: String, theirs: Totp? = null): Totp? {
        val host = siteToHost(site) ?: return null
        if (!vaults.hasVault()) return null
        allowed()
        synchronized(this) { takeApproval() }
        useWaiting()
        val mine = loadStore().codeFor(Limited(key, 1), host, username)
        counted(mine != null)
        if (mine == null || theirs == null || mine.piece.toInt() == 0) return mine
        return if (mine.piece == theirs.piece) null else try { totpJoin(mine, theirs) } catch (e: VultiException) { null }
    }

    /**
     * Review, on a bot's ask for logins while locked (SPEC.md 6.33): under
     * one approval, each bot and the quick access logins it may ask for,
     * as the vault last left them here. Empty: none kept, or not this vault's.
     */
    fun lockedBots(): List<LockedBot> {
        val own = publicKey?.invoke() ?: return emptyList()
        val sealed = vaults.lockedBots() ?: return emptyList()
        val main = vaults.homeVault() ?: return emptyList()
        synchronized(this) { takeApproval() }
        return try { openLockedBots(Limited(key, 1), own, vaultMark(main), sealed) }
        catch (e: VultiException.DeviceKey) { throw e } catch (e: VultiException) { emptyList() }
    }

    /**
     * Get for what a person types on the home screen: "github" finds every
     * login whose site is named github, each with its site, and any file
     * labelled github; "github.com" is that site only. One approval, one key
     * operation. Empty = "None found".
     */
    fun find(site: String): List<FoundLogin> {
        val query = getQuery(site) ?: return emptyList()
        if (!canGet()) return emptyList()
        allowed()
        synchronized(this) { takeApproval() }
        try { loadLockedUses() } catch (e: Exception) {}
        // What arrived answers first, from its entries (no key operation);
        // the stores are rebuilt after, off this thread (a rebuild is about
        // two key operations per site: thousands in a big vault).
        val (opened, sources) = synchronized(this) {
            val o = if (inFlight.isEmpty()) openWaiting() else emptyList()
            o to (inFlight + o)
        }
        val ownNew = sources.lastOrNull { !it.shared }
        val sharedNew = sources.lastOrNull { it.shared }
        // Files come back too, as names only ("Unlock to open").
        // Each result says whether it is from the shared logins: a locked Edit of one goes to the owner.
        val own = ownNew?.let { quickFindInEntriesRanked(it.entries, it.recent, query) } ?: loadStore().findWithFiles(Limited(key, 1), query)
        val shared = (sharedNew?.let { quickFindInEntries(it.entries, query) }
            ?: loadShared()?.findWithFiles(Limited(key, 1), query))?.map { it.copy(shared = true) }.orEmpty()
        if (opened.isNotEmpty()) rebuildAfter(opened)
        // Recent first (a stable sort: each store's own order after that).
        return recentOrder(own + shared, { it.site }, { it.username }, { it.recent }, { it.copy(recent = true) }).also {
            counted(it.isNotEmpty())
            note("get", query, it)
        }
    }

    /**
     * Get held: [find], but in what the decoy vault shows (and the
     * logins shared with this device, which show the same in either vault).
     * So a Get someone watches answers as the decoy will once it is unlocked.
     * No Recent marks or order from locked uses: those follow the real vault.
     * Recorded as a Get. One approval, one key operation.
     */
    fun findDecoy(site: String): List<FoundLogin> {
        val query = getQuery(site) ?: return emptyList()
        if (!canGet()) return emptyList()
        allowed()
        synchronized(this) { takeApproval() }
        settled()
        val own = if (!vaults.hasVault()) emptyList() else
            (vaults.loadDecoyQuick()?.let { QuickStore.fromBytes(it) } ?: QuickStore()).findWithFiles(Limited(key, 1), query)
        val shared = loadShared()?.findWithFiles(Limited(key, 1), query)?.map { it.copy(shared = true) }.orEmpty()
        return (own.map { it.copy(recent = false) } + shared.map { it.copy(recent = false) }).also {
            counted(it.isNotEmpty())
            note("get", query, it)
        }
    }

    /**
     * Locked Add: sealed with the main vault's public bytes into the inbox
     * (joins the vault's log at its next unlock) and an upsert into this
     * device's quick store, so Get finds it here straight away. One approval.
     * [toShared]: into the logins someone shared with this device (the
     * owner gets it) instead of its own vault. Null: its own vault when it
     * has one, otherwise the shared logins. A locked Edit of a shared login
     * passes true. [loginUrl]: a new login's login page (SPEC.md 6.20),
     * already through `normalizeLoginUrl`; it goes with the proposal only,
     * never into the quick store. [keepsPassword]: an Edit that left the
     * password as the form showed it, so approving it keeps the login's own
     * (this device's copy may be older). [changes]: an Edit's fields it
     * changes (`editFields`); approving it sets only those, so pass the whole
     * login all the same (a device from before reads it all). [noteLine]:
     * with "note_line", the line added under the login's notes as they are
     * then ([notes] carries this copy's notes with it).
     */
    fun saveLocked(site: String, username: String, password: String, totp: Totp? = null,
                   notes: String = "", editOf: String? = null, toShared: Boolean? = null, loginUrl: String? = null,
                   secondFactor: SecondFactor? = null, keepsPassword: Boolean = false, retire: Boolean = false, label: String = "",
                   changes: List<String> = emptyList(), noteLine: String = "",
                   /**
                    * False: the save goes to the inbox only (sealed to the owner's vault), and nothing
                    * readable to any file here: a bot's save of an ask-first login (SPEC.md 6.33),
                    * which keeps what it set in memory beside its grant.
                    */
                   quickStore: Boolean = true): Entry {
        val host = siteToHost(site) ?: throw ProtocolException("not a site")
        if (password.isEmpty()) throw ProtocolException("empty password")
        val own = vaults.homeVault()
        val shared = toShared ?: (own == null)
        val main = (if (shared) vaults.sharedVault() else own) ?: throw ProtocolException("no vault")
        synchronized(this) { takeApproval() }
        // A package waiting since an automatic sync first, so this save's upsert is not lost to it.
        useWaiting()
        val t = clockS().toULong()
        // A locked Edit ([editOf]: the login's username before) may change
        // the username and notes too, once approved at the next unlock.
        // A Retire ([retire], a member agent's, SPEC.md 6.28): an edit of the
        // login carrying retiredAt; the owner retires it, or not. Nothing in
        // the quick store changes until the owner's package says so.
        if (retire && editOf == null) throw ProtocolException("retire needs the login")
        // A label (SPEC.md 6.29): applied by the owner's device at once when the edit changes nothing else.
        val label = uniffi.vulti_ffi.cleanLabel(label) ?: throw ProtocolException("a label is 24 characters at most")
        val entry = Entry(newEntryId(), host, username, password, notes, true, t, t, false, totp = totp, editOf = editOf,
            loginUrl = if (editOf == null) loginUrl else null, secondFactor = secondFactor,
            keepsPassword = editOf != null && keepsPassword,
            retiredAt = if (retire) t else 0uL, label = label,
            changes = if (editOf != null) changes else emptyList(), noteLine = if (editOf != null) noteLine else "")
        queue(main, Vault.fromBytes(main).sealEntry(entry),
            UnsyncedNote(host, username, if (retire) "retire" else if (editOf == null) "add" else "edit", t), entry = entry)
        if (retire || !quickStore) return entry
        val quick = if (shared) loadShared() ?: QuickStore() else loadStore()
        // Two operations: the site's slot and its name slot.
        val k = Limited(key, 2)
        if (editOf != null) quick.upsertEdit(k, host, editOf, Credential(username, password, totp, notes))
        else quick.upsert(k, host, Credential(username, password, totp, notes))
        if (shared) vaults.saveSharedQuick(quick.toBytes()) else {
            vaults.saveQuick(quick.toBytes())
            vaults.recordActivity(if (editOf == null) "add" else "edit", host, now = t.toLong())
        }
        return entry
    }

    /**
     * A member's Edit of a secure note someone shared with this device
     * (SPEC.md 6.11): sealed with the shared vault into its inbox, like a
     * locked Edit of a shared login, naming the note by [id] (`FoundLogin.id`).
     * [changes]: "title" and/or "notes". The owner reviews it; the shared
     * quick store keeps the note as it was until the owner's next package.
     * One approval, taken here.
     */
    fun saveLockedNoteEdit(id: String, title: String, text: String, changes: List<String>): Entry {
        if (id.isEmpty()) throw ProtocolException("not a shared note")
        val keep = changes.filter { it == "title" || it == "notes" }
        if (keep.isEmpty()) throw ProtocolException("nothing changed")
        if (title.isBlank() && text.isBlank()) throw ProtocolException("empty note")
        val main = vaults.sharedVault() ?: throw ProtocolException("no shared vault")
        synchronized(this) { takeApproval() }
        useWaiting()
        val t = clockS().toULong()
        val entry = Entry(newEntryId(), "", "", "", text, false, t, t, false,
            item = uniffi.vulti_ffi.Item("note", title.trim(), emptyMap(), ""), editOf = id, changes = keep)
        queue(main, Vault.fromBytes(main).sealEntry(entry), UnsyncedNote(title.trim(), "", "edit", t))
        return entry
    }

    /**
     * Locked Add of a typed item (card, identity, wifi, note, ssh): sealed
     * with the main vault's public bytes into its inbox, like a locked login
     * Add, with a note ("add": the item's title, no username). One approval,
     * taken here; the quick store is not touched. A card's CVV stays an item
     * field. Joins the vault as a new entry at the next unlock or automatic
     * sync. Own vault only: the shared logins hold logins.
     * [photos] (a card's or an ID's, already cleaned JPEGs, PhotoPrep): each
     * is sealed into the blob store and queued first as a photo file entry in
     * "Scans", like a dropped file, and the item lists them by the ids they
     * will have in the vault (`acceptedEntryId`), so they join together.
     */
    fun saveLockedItem(kind: String, title: String, fields: Map<String, String>, notes: String = "",
                       photos: List<ByteArray> = emptyList()): Entry {
        if (Items.kind(kind) == null) throw ProtocolException("not a kind")
        if (!Items.canSave(title, fields, notes)) throw ProtocolException("empty item")
        if (photos.isNotEmpty() && !Items.scans(kind)) throw ProtocolException("no photos for this kind")
        val main = vaults.homeVault() ?: throw ProtocolException("no vault")
        synchronized(this) { takeApproval() }
        val t = clockS().toULong()
        val clean = fields - Items.PHOTOS
        var entry = Items.newEntry(kind, title, clean, notes, t)
        if (photos.isNotEmpty()) {
            val v = Vault.fromBytes(main)
            val label = uniffi.vulti_ffi.itemPhotoLabel(Item(kind, title.trim(), clean.filterValues { it.isNotEmpty() }))
            val at = t.toLong() * 1000
            // Sealed first, so a photo too large or not stored queues nothing.
            val blobs = mutableListOf<String>()
            val files = try {
                photos.take(Items.MAX_PHOTOS).mapIndexed { i, jpeg ->
                    if (jpeg.size.toULong() > maxFileSize()) throw ProtocolException("too large")
                    val sealed = sealFile(jpeg)
                    if (!vaults.blobs.write(sealed.blobId, sealed.blob)) throw ProtocolException("blob not stored")
                    blobs += sealed.blobId
                    val name = PhotoClean.name(at, i)
                    val file = FileRef(label.trim().ifEmpty { defaultLabel(name) }, name, PhotoClean.MIME, jpeg.size.toULong(),
                        sealed.blobId, sealed.key, folderPath(Items.SCANS))
                    Entry(newEntryId(), "", "", "", "", false, t, t, false, file)
                }
            } catch (e: Throwable) {
                blobs.forEach { vaults.blobs.delete(it) } // no entry names them: nothing would ever remove them
                throw e
            }
            val ids = files.map { f ->
                val sealed = v.sealEntry(f)
                queue(main, sealed, UnsyncedNote(f.file!!.label, f.file!!.name, "file", t), f.file!!.blob)
                acceptedEntryId(sealed)
            }
            entry = entry.copy(item = itemWithPhotos(entry.item!!, ids))
        }
        queue(main, Vault.fromBytes(main).sealEntry(entry), UnsyncedNote(itemTitle(entry.item!!), "", "add", t))
        return entry
    }

    /**
     * A file that reached the locked app (a drop): encrypted into the blob
     * store and its entry queued in the main vault's inbox with a note
     * ("file": its label and file name), like a locked Add. No key operation
     * and not in the quick store: the app asks its one user check for the
     * whole drop first. It joins the vault at the next unlock or automatic
     * sync. [folder]: where it sat under a dropped folder ("Taxes/2025").
     */
    fun saveLockedFile(name: String, mime: String, bytes: ByteArray, folder: String = "", label: String = "", notes: String = ""): Entry {
        val main = vaults.homeVault() ?: throw ProtocolException("no vault")
        if (bytes.size.toULong() > maxFileSize()) throw ProtocolException("too large")
        val sealed = sealFile(bytes)
        if (!vaults.blobs.write(sealed.blobId, sealed.blob)) throw ProtocolException("blob not stored")
        val t = clockS().toULong()
        val file = FileRef(label.trim().ifEmpty { defaultLabel(name) }, name, mime, bytes.size.toULong(), sealed.blobId, sealed.key, folderPath(folder))
        val entry = Entry(newEntryId(), "", "", "", notes, false, t, t, false, file)
        try {
            queue(main, Vault.fromBytes(main).sealEntry(entry), UnsyncedNote(file.label, name, "file", t), sealed.blobId)
        } catch (e: Throwable) {
            vaults.blobs.delete(sealed.blobId) // no entry names it: nothing would ever remove it
            throw e
        }
        return entry
    }

    /**
     * A passkey sign-in: under one approval, the passkeys of this device's own
     * vault for exactly [rpId] (only the ids in [allow], if the site sent any).
     * One key operation.
     */
    fun passkeys(rpId: String, allow: List<ByteArray>): List<Passkey> {
        val rp = rpId.lowercase()
        if (siteKey(rp) == null || !vaults.hasVault()) return emptyList()
        allowed()
        synchronized(this) { takeApproval() }
        settled()
        return loadStore().passkeys(Limited(key, 1), rp, allow).also {
            counted(it.isNotEmpty())
            if (it.isEmpty()) vaults.recordActivity("get_none", now = clockS()) else vaults.recordActivity("passkey", rp, now = clockS())
        }
    }

    /**
     * A site asks to save a passkey: the locked Add flow, own vault only. One
     * approval; the new passkey goes into this device's quick store (usable at
     * once), into the list the system shows, and to [propose]: by default the
     * main vault's inbox, which the next unlock always adds as a new entry.
     * While the main vault is unlocked the caller adds it to the vault itself.
     * Throws [PasskeyExistsException] if this device already holds one of
     * [excluded] for the site (the site says the account has it).
     */
    fun createPasskey(rpId: String, userName: String, userHandle: ByteArray, excluded: List<ByteArray>,
                      propose: ((Entry) -> Unit)? = null): Passkey {
        val main = vaults.homeVault() ?: throw ProtocolException("no vault")
        val pk = passkeyCreate(rpId, userHandle, userName, "", clockS().toULong())
        val host = siteToHost(pk.rpId) ?: throw ProtocolException("not a site")
        synchronized(this) { takeApproval() }
        settled()
        val quick = loadStore()
        // At most two operations: the exclude check and the site's slot.
        val k = Limited(key, 2)
        if (excluded.isNotEmpty() && quick.passkeys(k, pk.rpId, excluded).isNotEmpty()) throw PasskeyExistsException()
        val t = clockS().toULong()
        val entry = Entry(newEntryId(), pk.rpId, pk.userName, "", "", true, t, t, false, passkey = pk)
        if (propose != null) propose(entry)
        else queue(main, Vault.fromBytes(main).sealEntry(entry), UnsyncedNote(host, pk.userName, "passkey", t))
        quick.upsert(k, host, Credential(pk.userName, "", null, "", pk))
        vaults.saveQuick(quick.toBytes())
        vaults.addPasskey(PasskeyIdentity(pk.rpId, pk.credentialId, pk.userHandle, pk.userName))
        return pk
    }

    /**
     * A browser's Save while the vault that is unlocked is not the main one
     * (the decoy vault, which Save never uses): the login also goes into the
     * main vault's inbox and joins it at its next unlock. Sealing needs only
     * the vault's public bytes, so no approval and no key; the quick store is
     * not touched. False when there is no main vault or nothing to save.
     */
    fun saveForMain(site: String, username: String, password: String): Boolean {
        val host = siteToHost(site) ?: return false
        if (password.isEmpty()) return false
        val main = vaults.homeVault() ?: return false
        val t = clockS().toULong()
        val entry = Entry(newEntryId(), host, username, password, "", true, t, t, false)
        queue(main, Vault.fromBytes(main).sealEntry(entry), UnsyncedNote(host, username, "add", t), entry = entry)
        return true
    }

    /**
     * Automatic sync (APP-PROTOCOL.md "A locked device of the vault", "A
     * member"): a device package or share package that came while locked is
     * opened by the next Get, Fill or Add, under that one approval and before
     * the lookup, and the quick store is rebuilt from it; then it is deleted.
     * A device package whose mark is not the main vault's, or whose `seq` is
     * not above the last one used, is deleted without being used; a share
     * package is taken only as a scanned one would be. Trouble with a package
     * never stands in the way of the Get. True if a store was rebuilt.
     */
    fun useWaiting(): Boolean {
        settled()
        return synchronized(this) { openWaiting() }.count { build(it) } > 0
    }

    /** A package opened (one key operation) and checked: what its store is rebuilt from, then how it is kept or dropped. */
    /** [recent]: those of [entries] in Recent, by id (a device package's `recent`). */
    private class Opened(val entries: List<Entry>, val shared: Boolean, val use: (ByteArray) -> Unit, val discard: () -> Unit,
                         val recent: List<String> = emptyList())

    /** What a Get opened and is still writing into the stores, oldest first: lookups meanwhile answer from it. */
    private var inFlight: List<Opened> = emptyList()
    private var rebuilder: Thread? = null

    /** Rebuilds [opened]'s stores on a thread of its own, after any rebuild already running. */
    private fun rebuildAfter(opened: List<Opened>) = synchronized(this) {
        inFlight = inFlight + opened
        val before = rebuilder
        rebuilder = Thread({
            before?.join()
            opened.forEach { build(it) }
            synchronized(this) { inFlight = inFlight.drop(opened.size) }
        }, "quick-rebuild").apply { isDaemon = true; start() }
    }

    /** Returns once no rebuild a Get left is running. Anything else that reads or writes a store waits for it. */
    fun settled() {
        while (true) {
            val t = synchronized(this) { rebuilder } ?: return
            t.join()
            synchronized(this) { if (rebuilder === t) rebuilder = null }
        }
    }

    private fun build(o: Opened): Boolean = try {
        val decoys = decoysFor(slotNames(o.entries)).toUInt()
        o.use((if (o.recent.isEmpty()) QuickStore.rebuild(key, o.entries, decoys)
               else QuickStore.rebuildRanked(key, QuickKeyMemo(), o.entries, o.recent, decoys)).toBytes())
        true
    } catch (e: VultiException.DeviceKey) {
        false // no approval in its window: kept for the next Get
    } catch (e: Exception) {
        o.discard()
        false
    }

    /** Opens what waits (one key operation each); drops packages that do not count. */
    private fun openWaiting(): List<Opened> {
        val out = mutableListOf<Opened>()
        val dp = vaults.devicePackage()
        val own = publicKey?.invoke()
        val main = vaults.homeVault()
        if (dp != null && own != null && main != null) {
            try {
                val p = openDevicePackage(key, own, dp)
                if (p.mark == vaultMark(main) && p.seq.toLong() > vaults.deviceSeq()) {
                    val seq = p.seq.toLong()
                    out += Opened(p.entries, false, { vaults.saveQuick(it); vaults.dropDevicePackage(dp, seq) },
                        { vaults.dropDevicePackage(dp, 0L) }, p.recent)
                } else vaults.dropDevicePackage(dp, 0L)
            } catch (e: VultiException.DeviceKey) {
                return out // no approval in its window: kept for the next Get
            } catch (e: Exception) {
                vaults.dropDevicePackage(dp, 0L)
            }
        }
        val ws = vaults.waitingShare()
        val m = vaults.membership()
        if (ws != null && m != null) {
            try {
                val pkg = openSharePackage(key, m.key, ws)
                val roster = pkg.roster.mapKeys { it.key.toInt() }
                Vault.fromBytes(pkg.vault).unlockChallenge() // parses and is usable
                if (vaultMark(pkg.vault) == m.mark && pkg.member == m.member && m.older(pkg.version.toLong(), pkg.seq.toLong()) &&
                    roster.keys.size >= 2 && roster.keys.all { it in 1..3 } && roster.values.all { Pins.valid(it) } &&
                    main?.contentEquals(pkg.vault) != true) {
                    out += Opened(pkg.logins, true, { vaults.acceptShare(pkg, ws, it, m.key); vaults.dropWaitingShare(ws) },
                        { vaults.dropWaitingShare(ws) })
                } else vaults.dropWaitingShare(ws)
            } catch (e: VultiException.DeviceKey) {
                return out
            } catch (e: Exception) {
                vaults.dropWaitingShare(ws)
            }
        }
        return out
    }

    /**
     * A member's share package (APP-PROTOCOL.md "The package"): one key
     * operation, under the approval given right after the scan. Throws
     * [NotApprovedException] without one.
     */
    fun openShare(ownKey: ByteArray, sealed: ByteArray): SharePackage {
        synchronized(this) { takeApproval() }
        return openSharePackage(Limited(key, 1), ownKey, sealed)
    }

    /**
     * The unlocked vault's "with me" list: the sites in the last package
     * taken, names only, one per site, and with [notes] the shared notes'
     * titles after them, then the shared cards, IDs, Wi-Fi networks and SSH
     * keys by title and the shared files by label. One key operation, under an approval still in its
     * window (the unlock's). Null: no package kept.
     */
    fun sharedSites(notes: Boolean = false): List<String>? {
        val m = vaults.membership() ?: return null
        val sealed = vaults.sharedPackage() ?: return null
        synchronized(this) { if (approvedAt == 0L || clockMs() - approvedAt > authWindowMs) throw NotApprovedException() }
        val p = try { openSharePackage(Limited(key, 1), m.key, sealed) } catch (e: VultiException.DeviceKey) { throw NotApprovedException() }
        // The sites, then ([notes]) the shared notes by title.
        return p.logins.filter { !it.deleted && it.file == null && it.host.isNotEmpty() }
            .map { siteKey(it.host) ?: it.host.lowercase() }.toSortedSet().toList() +
            (if (notes) p.logins.filter { !it.deleted && it.item?.kind == "note" }.map { Items.title(it.item!!) }.sorted() +
                p.logins.filter { !it.deleted && it.item != null && it.item?.kind != "note" }.map { Items.title(it.item!!) }.sorted() +
                p.logins.filter { !it.deleted }.mapNotNull { it.file?.label }.sorted() else emptyList())
    }

    /**
     * Opening a file shared with this device (APP-PROTOCOL.md "Files for a
     * member"), under the approval of the Get that found it: no key
     * operation, the key is in [ref] (`FoundLogin.fileRef`). [blob]: where
     * the copy is, `member/blobs/` unless given (an account on a computer
     * reads the shared folder in place). Null: "Not on this device yet" (no
     * copy, or one that is not the blob [ref] names).
     */
    fun openSharedFile(ref: FileRef, blob: (String) -> ByteArray? = { vaults.memberBlobs.read(it) }): ByteArray? {
        if (!vaults.isMember() || !isFileBlobId(ref.blob)) return null
        val bytes = blob(ref.blob) ?: return null
        return try { openFile(ref, bytes) } catch (e: VultiException) { null }
    }

    /** The shared file's blob is on this device ("Open" and "Save…" work). */
    fun hasSharedFile(ref: FileRef): Boolean = vaults.isMember() && vaults.memberBlobs.has(ref.blob)

    /**
     * A member's withdrawn Edit (a remote agent's, before it was delivered):
     * its own copy of the shared login, now named [editOf], goes back to
     * [cred]. The shared quick store only; one approval.
     */
    fun restoreShared(host: String, editOf: String, cred: Credential) {
        synchronized(this) { takeApproval() }
        settled()
        val quick = loadShared() ?: return
        quick.upsertEdit(Limited(key, 2), host, editOf, cred)
        vaults.saveSharedQuick(quick.toBytes())
    }

    /**
     * The logins in the last package taken, with their entry ids (a remote
     * agent finds a login by id). One key operation, under an approval still
     * in its window. Null: no package kept.
     */
    fun sharedLogins(): List<Entry>? =
        sharedPackageOpened()?.logins?.filter { !it.deleted && it.file == null && it.host.isNotEmpty() }

    /**
     * The last package taken, opened: [sharedLogins] and, for a bot on Ask
     * first, its `askFirst` logins (SPEC.md 6.33). Same rules as [sharedLogins].
     */
    fun sharedPackageOpened(): SharePackage? {
        val m = vaults.membership() ?: return null
        val sealed = vaults.sharedPackage() ?: return null
        synchronized(this) { if (approvedAt == 0L || clockMs() - approvedAt > authWindowMs) throw NotApprovedException() }
        return try { openSharePackage(Limited(key, 1), m.key, sealed) } catch (e: VultiException.DeviceKey) { throw NotApprovedException() }
    }

    /** The sites a package's logins put in the quick store (for its decoys). */
    fun sharedSites(logins: List<Entry>): Int =
        logins.filter { it.quick && !it.deleted && inQuick(it) }.mapNotNull { quickSite(it) }.toSet().size

    /**
     * The key operations their quick store needs, for the progress bar: one
     * per site name (google.com and google.de are one), one per IP address.
     * What the memo counts as it goes.
     */
    fun keyOperations(logins: List<Entry>): Int = quickKeyOperations(logins).toInt()

    /**
     * The member's quick store from a package's logins (`QuickStore.rebuild`),
     * under the same approval as [openShare]: like any rebuild, only inside
     * its window. [memo] keeps what the key answered, so a rebuild that ran
     * out of window carries on from there under the next approval; [onKey]
     * runs after each key operation (progress). Returns `QuickStore.toBytes()`
     * for [Vaults.acceptShare].
     */
    fun buildShared(logins: List<Entry>, memo: QuickKeyMemo = QuickKeyMemo(), onKey: () -> Unit = {}): ByteArray {
        synchronized(this) { if (approvedAt == 0L || clockMs() - approvedAt > authWindowMs) throw NotApprovedException() }
        val counting = object : DeviceKeyProvider {
            override fun ecdh(peerPublicKey: ByteArray): ByteArray {
                // Past the window the key would refuse (or prompt): stop and keep what is done.
                synchronized(this@QuickTier) { if (clockMs() - approvedAt > authWindowMs) throw VultiException.DeviceKey("window passed") }
                return key.ecdh(peerPublicKey).also { onKey() }
            }
        }
        return try {
            // Its shared notes take name slots too.
            QuickStore.rebuildWith(counting, memo, logins, decoysFor(slotNames(logins)).toUInt()).toBytes()
        } catch (e: VultiException.DeviceKey) {
            throw NotApprovedException()
        }
    }

    /**
     * After every reconcile while unlocked: remember what the store should
     * hold. [vault] is the unlocked vault's `Vault.toBytes()`: any vault but the
     * main one leaves the quick store alone.
     */
    fun noteEntries(vault: ByteArray, entries: List<Entry>, session: VaultSession? = null) {
        // A reconcile that finished as the vault locked: the session has no Recent any more, and
        // the store would be rebuilt without its order.
        if (session?.isLocked == true) return
        val main = vaults.isHomeVault(vault)
        // Each site's logins most recently used first, so a locked Get lists them that way.
        // Recent only grows during an unlock; a session that is locking reads empty for a moment,
        // so the last one seen for this session stands in.
        val recent = (if (main && session != null) session.recent else emptyMap()).let { r ->
            synchronized(this) { if (r.isEmpty() && session != null && session === lastSession) lastRecent else r }
        }
        val byUse = byRecent(entries, recent)
        // This device's piece of each code, never a whole one (SPEC.md 6.23).
        val ordered = if (main && session != null) session.codePieces(byUse) else byUse
        // What the decoy vault shows: Get held searches only these (findDecoy).
        val decoy = if (main && session != null) try { session.decoyIds() } catch (e: Exception) { emptySet() } else emptySet()
        synchronized(this) {
            if (main) { lastEntries = entries; lastSession = session; lastRecent = recent }
            // Equal to what was last built: nothing to do. Not while a rebuild runs: it is writing
            // something else (a change since taken back), and this must be built after it.
            wanted = if (!main || (rebuilding == 0 && built == signature(ordered, recent.keys) && builtDecoy == decoy)) null else ordered
            wantedSeq = ++notedSeq
            keyRefused = false
            if (wanted != null) { wantedRecent = recent.keys.toList(); wantedDecoy = decoy }
            if (main && session != null && session !== memoSession) {
                memoSession = session
                memo.clear()
                memo = openMemo(session) ?: QuickKeyMemo()
            }
        }
    }

    private fun openMemo(session: VaultSession): QuickKeyMemo? = try {
        val own = publicKey?.invoke()
        val sealed = vaults.loadQuickMemo()
        if (own == null || sealed == null) null else session.openQuickMemo(own, sealed)
    } catch (e: Exception) { null }

    private fun saveMemo(memo: QuickKeyMemo, session: VaultSession?) {
        // Empty: nothing to keep, or locked meanwhile (which clears it): the sealed one stays.
        if (session == null || memo.count() == 0uL) return
        try {
            val own = publicKey?.invoke() ?: return
            vaults.saveQuickMemo(session.sealQuickMemo(memo, own))
        } catch (e: Exception) {}
    }

    /**
     * Logins used from a locked Get (site key and username to when), newest
     * [RECENT_KEPT]. Kept on disk as one note sealed to the quick key
     * ([Vaults.lockedRecent]), read under the first Get's approval after a
     * restart ([loadLockedUses]), so a use still shows after Android ends
     * the app.
     */
    private val lockedUses = HashMap<String, Long>()
    /** The sealed note was read (or there was none): [used] may replace it. */
    @Volatile private var lockedLoaded = false

    /** Under a Get's approval: the sealed uses into [lockedUses], once per process. One key operation. */
    private fun loadLockedUses() {
        if (lockedLoaded) return
        val sealed = vaults.lockedRecent()
        val own = publicKey?.invoke()
        if (sealed == null || own == null) { lockedLoaded = true; return }
        val n = try { openUnsyncedNote(Limited(key, 1), own, sealed) }
            catch (e: VultiException.DeviceKey) { return } // window passed: next Get
            catch (e: Exception) { vaults.saveLockedRecent(null); lockedLoaded = true; return }
        try {
            if (n.kind == LOCKED_RECENT) {
                val got = (Json.parse(n.username) as? List<*>).orEmpty().mapNotNull { p ->
                    val l = p as? List<*> ?: return@mapNotNull null
                    val k = l.getOrNull(0) as? String ?: return@mapNotNull null
                    val at = (l.getOrNull(1) as? Number)?.toLong() ?: return@mapNotNull null
                    k to at
                }
                synchronized(lockedUses) { for ((k, at) in got) if ((lockedUses[k] ?: -1L) < at) lockedUses[k] = at }
            }
        } catch (e: Exception) {}
        lockedLoaded = true
    }

    /** [lockedUses] to disk, sealed to the quick key (no key operation). Padded, so its size says little of how many. */
    private fun saveLockedUses() {
        if (!lockedLoaded) return // the old note is not read yet: replacing it would lose it
        val own = publicKey?.invoke() ?: return
        val top = synchronized(lockedUses) {
            val t = lockedUses.entries.sortedByDescending { it.value }.take(RECENT_KEPT)
            lockedUses.keys.retainAll(t.map { it.key }.toSet())
            t.map { listOf(it.key, it.value) }
        }
        val text = Json.write(top)
        val padded = text + " ".repeat((LOCKED_RECENT_PAD - text.length % LOCKED_RECENT_PAD) % LOCKED_RECENT_PAD)
        try { vaults.saveLockedRecent(sealUnsyncedNote(own, UnsyncedNote("", padded, LOCKED_RECENT, clockS().toULong()))) } catch (e: Exception) {}
    }

    /**
     * Recent first: those used from a locked Get since, newest first, then
     * those the store marks, then the rest as they were. Each of the first is
     * marked too.
     */
    private fun <T> recentOrder(found: List<T>, site: (T) -> String, user: (T) -> String, marked: (T) -> Boolean, mark: (T) -> T): List<T> {
        val uses = synchronized(lockedUses) { HashMap(lockedUses) }
        fun usedAt(x: T): Long? = if (uses.isEmpty()) null else siteKey(site(x))?.let { uses[it + "\u0000" + user(x)] }
        return found.withIndex().sortedWith(compareByDescending<IndexedValue<T>> { usedAt(it.value) ?: -1L }
            .thenByDescending { marked(it.value) }.thenBy { it.index })
            .map { if (usedAt(it.value) != null && !marked(it.value)) mark(it.value) else it.value }
    }

    /** The main vault's entries and session as last noted while unlocked, for [takeUses]. */
    private var lastEntries: List<Entry>? = null
    private var lastSession: VaultSession? = null
    /** [lastSession]'s Recent as [noteEntries] last saw it. */
    private var lastRecent: Map<String, Long> = emptyMap()

    /**
     * A login copied from a locked Get ([site] and [username], as Get showed
     * them): noted for Recent, sealed to the quick key (no key operation, no
     * approval). The next unlock reads it; until then Get keeps its order.
     */
    fun used(site: String, username: String) {
        val host = siteToHost(site) ?: return
        if (!vaults.hasVault()) return
        // The next Get, still locked, lists it first and marks it (this process only: nothing on disk names it).
        siteKey(host)?.let { k -> synchronized(lockedUses) { lockedUses[k + "\u0000" + username] = clockS() }; saveLockedUses() }
        // Into the box too, sealed to the vault: any device's next unlock, or one this
        // device meets while locked, puts it in Recent (APP-PROTOCOL "Activity while locked").
        vaults.recordActivity(USED, host, username, now = clockS())
        try {
            val own = publicKey?.invoke() ?: return
            val note = UnsyncedNote(host, username, "used", clockS().toULong())
            vaults.addUse(sealUnsyncedNote(own, note))
            // And told to the vault's other devices, sealed to each one's quick key, so their locked
            // home lists it with no device unlocked (APP-PROTOCOL "Uses told by a locked device").
            vaults.tellUse(note.copy(by = ownName().trim().take(64)), own)
        } catch (e: Exception) {}
    }

    /**
     * A login filled on a site it is not saved for ([site], [username]: the
     * login as Get showed it; [page]: where it was filled): that site becomes
     * one of its alternate sites (SPEC.md 6.32). Noted in the activity box,
     * sealed to the vault (no key operation, no approval); the next unlock,
     * here or on a device this one meets, adds it. True when it was noted.
     */
    fun usedOn(site: String, username: String, page: String): Boolean {
        if (!vaults.hasVault()) return false
        val home = siteKey(siteToHost(site) ?: site) ?: return false
        val alt = siteKey(siteToHost(page) ?: page) ?: return false
        if (home == alt) return false
        vaults.recordActivity(ALT_SITE, "$home $alt", username, now = clockS())
        return true
    }

    /**
     * Unlocked, within an approval: the uses noted while locked go into
     * Recent (one key operation each) and are emptied. True if any were taken.
     */
    private fun takeUses(): Boolean {
        val notes = vaults.useNotes()
        if (notes.isEmpty()) return false
        val (entries, session) = synchronized(this) {
            if (approvedAt == 0L || clockMs() - approvedAt > authWindowMs) return false
            (lastEntries ?: return false) to (lastSession ?: return false)
        }
        val own = publicKey?.invoke() ?: return false
        val k = Limited(key, notes.size)
        val ids = HashMap<String, Long>()
        for (sealed in notes) {
            val n = try { openUnsyncedNote(k, own, sealed) } catch (e: VultiException.DeviceKey) { return false } catch (e: Exception) { null }
                ?: continue // not readable (another key): dropped
            if (n.kind != "used") continue
            val key = siteKey(n.site)
            for (e in entries) if (!e.deleted && e.username == n.username && siteKey(e.host) == key) {
                val at = n.at.toLong()
                if ((ids[e.id] ?: -1L) < at) ids[e.id] = at
            }
        }
        // Any noted while these were read stay for next time.
        vaults.keepUses(vaults.useNotes().drop(notes.size))
        // Now in Recent, and in the store's marks at its rebuild: the locked list of them is done with.
        synchronized(lockedUses) { lockedUses.clear() }
        lockedLoaded = true
        vaults.saveLockedRecent(null)
        session.noteUsedAt(ids)
        try { session.shareRecent() } catch (e: Exception) {}
        noteEntries(session.vaultBytes, entries, session)
        return true
    }

    /**
     * Rebuild now if the store is dirty. True if rebuilt. Within an
     * approval's window, with the key; past it, only when the key answers
     * this unlock already has cover every site (an edit, a Recent change):
     * no key operation is made, and a rebuild that would need one (a new
     * site) is left dirty, for an "Update quick access" approval. So a
     * change asks for the user only when the key itself is needed, as on
     * iPhone and Mac, whose one approval lasts the unlock.
     */
    fun rebuildIfApproved(): Boolean {
        var any = false
        // What a sync noted while a rebuild ran is rebuilt now, not left for a prompt.
        while (rebuildOnce()) { any = true; if (!isDirty) break }
        return any
    }

    /** Counts [locked]: a rebuild that started before the last one writes nothing. */
    private var generation = 0

    /** Rebuilds running now. What [noteEntries] notes meanwhile stays wanted, even when it equals [built]. */
    private var rebuilding = 0

    /**
     * The order of what [noteEntries] noted: rebuilds run on several threads
     * (a sync's, the lock's, the app's), and one of older contents that
     * finishes after a newer one must not replace it.
     */
    private var notedSeq = 0L
    private var wantedSeq = 0L
    private var builtSeq = 0L

    private fun rebuildOnce(): Boolean {
        synchronized(this) { rebuilding++ }
        try { return rebuildWanted() } finally { synchronized(this) { rebuilding-- } }
    }

    private fun rebuildWanted(): Boolean {
        settled()
        try { takeUses() } catch (e: Exception) {}
        var noKey = false
        var gen = 0
        var seq = 0L
        val (entries, recent, decoyIds) = synchronized(this) {
            val w = wanted ?: return false
            gen = generation
            seq = wantedSeq
            // A store with nothing to seal (a new, empty vault) needs no key: it is built at any time.
            if (needsKey(w) && (approvedAt == 0L || clockMs() - approvedAt > authWindowMs)) noKey = true
            Triple(w, wantedRecent, wantedDecoy)
        }
        val sites = slotNames(entries)
        val (memo, session) = synchronized(this) { memo to memoSession }
        building = true
        val fresh = try {
            // Only new sites cost a key operation: with a big vault a full rebuild is thousands.
            QuickStore.rebuildRanked(if (noKey) Limited(key, 0) else key, memo, entries, recent, decoysFor(sites).toUInt())
        } catch (e: VultiException.DeviceKey) {
            synchronized(this) { if (wanted === entries) keyRefused = true }
            return false // window passed; stays dirty
        } finally {
            building = false
        }
        // The decoy's store: its sites are the vault's own, so the memo answers them all
        // (no key operation). No Recent marks: those are the real vault's. On a copy of
        // the memo: a rebuild keeps only the answers it used, and the decoy's few would
        // leave the next rebuild of the vault needing the key (an "Update quick access").
        // Retired logins the decoy shows ("Use retired logins as decoy") are in use there; their
        // sites are not in the vault's store, so each may cost one key operation.
        val retired = entries.count { it.id in decoyIds && it.retiredAt != 0uL }
        val decoy = entries.filter { it.id in decoyIds }.map { if (it.retiredAt == 0uL) it else it.copy(retiredAt = 0uL) }
        val decoyStore = try {
            memo.copy().use { QuickStore.rebuildRanked(Limited(key, if (noKey) 0 else retired), it, decoy, emptyList(), decoysFor(slotNames(decoy)).toUInt()) }
        } catch (e: Exception) { null }
        // Locked, or no longer the main vault ("Use for Get and Add" off), while it was
        // built (a sync's rebuild runs on the link's thread): nothing is written. The memo
        // first, outside this lock (sealing it takes the session's); the stores under it, so
        // [locked] cannot come between the check and the writes.
        if (synchronized(this) { generation != gen } || !vaults.hasVault()) return false
        saveMemo(memo, session)
        synchronized(this) {
            if (generation != gen || !vaults.hasVault()) return false
            // Newer contents were built while this ran: they stay.
            if (seq < builtSeq) return true
            builtSeq = seq
            vaults.saveQuick(fresh.toBytes())
            decoyStore?.let { vaults.saveDecoyQuick(it.toBytes()) }
            vaults.savePasskeys(passkeyIdentities(entries))
            built = signature(entries, recent)
            builtDecoy = if (decoyStore != null) decoyIds else null
            if (wanted === entries) wanted = null
            // Noted meanwhile with the same contents (a sync that changed nothing): nothing to do.
            else if (wanted?.let { signature(it, wantedRecent) } == built) wanted = null
            rebuilds++
        }
        return true
    }

    /**
     * At lock, and when the main vault changes: forget the entries. A dirty
     * store keeps its last contents until the next unlock.
     */
    @Synchronized
    fun locked() {
        generation++
        wanted = null
        built = null
        builtDecoy = null
        lastEntries = null
        lastSession = null
        memo.clear()
        memoSession = null
        approvalUnused = false
    }

    /** What the core's rebuild writes: a login, a one-time code alone, or a passkey. */
    // A retired entry is never in the store (SPEC.md 6.28).
    private fun inQuick(e: Entry) = e.retiredAt == 0uL && (e.password.isNotEmpty() || e.totp != null || e.passkey != null)

    /** Where the core puts a login: a passkey under its rpId's site, anything else under its host's. */
    private fun quickSite(e: Entry): String? = siteKey(e.passkey?.rpId ?: e.host)

    /**
     * The names the store seals, for its decoys: each quick site, each file
     * label and card title, and "card" (a title that is also a site's name
     * shares its slot), so the store's size says nothing of how many of each.
     */
    private fun slotNames(entries: List<Entry>): Int {
        val sites = entries.filter { it.quick && !it.deleted && inQuick(it) }.mapNotNull { quickSite(it) }.toSet()
        fun name(t: String) = t.trim().lowercase().split(Regex("\\s+")).joinToString(" ")
        val names = entries.filter { !it.deleted }.mapNotNull { it.file?.label }.map(::name).filter { it.isNotEmpty() && '.' !in it }.toMutableSet()
        val items = entries.filter { isQuickItem(it) }
        items.forEach { names += name(itemTitle(it.item!!)) }
        // And each kind's word ("card", "id", "wifi", "note", "ssh"), and an ID's kind of document.
        items.forEach { names += KIND_WORDS[it.item!!.kind] ?: "card" }
        items.mapNotNull { it.item!!.fields["document"] }.forEach { names += name(it) }
        return sites.size + names.count { '.' !in it }
    }

    /** The rebuild of [entries] seals at least one site or file label with the key. */
    private fun needsKey(entries: List<Entry>) =
        entries.any { !it.deleted && ((it.quick && inQuick(it) && quickSite(it) != null) || it.file != null || isQuickItem(it)) }

    /** A card the store holds (SPEC.md 6.24): found by its title and by "card". */
    private fun isQuickCard(e: Entry) = !e.deleted && e.item?.kind == "card" && !e.item?.fields?.get("number")?.trim().isNullOrEmpty()

    /** Any item the store holds: a card (above), an ID, a Wi-Fi network, a secure note or an SSH key (SPEC.md 6.25). */
    private fun isQuickItem(e: Entry) = e.retiredAt == 0uL && (isQuickCard(e) || (!e.deleted && e.item?.kind in QUICK_ITEM_KINDS))

    /**
     * Everything the quick store holds per site, so adding or changing a code
     * also marks it dirty, and each live file's label and name (Get finds a
     * file by its label).
     */
    /**
     * What a rebuild writes, and in what order: a change of either is a new
     * store. The order is each site's logins as [byRecent] put them.
     */
    private fun signature(entries: List<Entry>, recent: Collection<String>) = contents(entries) to (entries
        .filter { it.quick && !it.deleted && inQuick(it) && quickSite(it) != null }
        .map { quickSite(it)!! + "\u0000" + it.username + (if (it.id in recent) "\u0000recent" else "") } +
        // An item opened is marked too.
        entries.filter { isQuickItem(it) }.map { "item\u0000" + it.item!!.title + (if (it.id in recent) "\u0000recent" else "") })

    private fun contents(entries: List<Entry>) = (entries
        .filter { it.quick && !it.deleted && inQuick(it) && quickSite(it) != null }
        .map { listOf(quickSite(it)!!, it.username, it.password, it.totp?.let { t -> "${t.secret}|${t.digits}|${t.period}|${t.algorithm}" } ?: "", it.notes,
                it.passkey?.let { p -> B64.encode(p.credentialId) } ?: "",
                // Its alternate sites are slots of their own: a change there is a new store.
                it.altHosts.joinToString(",")) } +
        entries.filter { !it.deleted && it.retiredAt == 0uL }.mapNotNull { e -> e.file?.let { listOf("file", it.label, it.name) } } +
        // An item: its kind, title, fields, text and CVV piece, so adding or changing one rebuilds the store.
        entries.filter { isQuickItem(it) }.map { e -> val i = e.item!!
            listOf("item", i.kind, i.title) + i.fields.toSortedMap().map { (k, v) -> "$k=$v" } +
                listOf(e.notes, e.totp?.let { t -> "${t.secret}|${t.piece}" } ?: "") })
        .sortedWith { a, b -> a.joinToString("\u0000").compareTo(b.joinToString("\u0000")) }

    companion object {
        /** Pad the slot count to a multiple of 16, with at least 4 decoys. */
        fun decoysFor(sites: Int): Int {
            val total = ((sites + 4 + 15) / 16) * 16
            return total - sites
        }
    }
}
