// Homes (docs/SPEC.md 6.37, docs/APP-PROTOCOL.md "Homes"): a device keeps
// everything it has for a vault in a home, and has one or two. Each home is
// a folder `homes/<n>` with a store, a Vaults and a quick tier of its own;
// nothing reads another home's folder through a store. What the device keeps
// once (its keys, the Get limit, its name, its network identity, its
// settings, `front`) is not here.
//
// The platform moves the folders ([HomeFiles]); what they mean is decided
// here ([Homes]). No vault name, tag or entry id is ever kept or logged.
package com.vulti.engine

import java.util.concurrent.CopyOnWriteArrayList
import uniffi.vulti_ffi.DeviceKeyProvider

/** A home's colour (`homes/<n>/home.json`): chosen on this device, never sent to another, never in a backup. */
object HomeColour {
    const val GOLD = "gold"
    const val TEAL = "teal"

    /** The eight, in the order the picker shows them and a new home takes the first free one. */
    val ALL = listOf(GOLD, TEAL, "blue", "violet", "magenta", "red", "green", "grey")

    /** What a home with no `home.json` (or one that cannot be read) has. */
    fun byDefault(home: Int) = if (home == 0) GOLD else TEAL

    /** `{"v":1,"colour":"<name>"}`. */
    fun toBytes(colour: String): ByteArray = Json.write(mapOf("v" to 1, "colour" to colour)).toByteArray(Charsets.UTF_8)

    /** The name as stored (maybe one this version does not know), or null: missing or unreadable. */
    fun stored(bytes: ByteArray?): String? = try {
        bytes?.let { (Json.parseObject(String(it, Charsets.UTF_8))["colour"] as? String)?.takeIf { c -> c.isNotEmpty() && c.length <= 32 } }
    } catch (_: Exception) { null }

    /**
     * What is shown for [stored] in [home] when the other home shows
     * [other] (null: there is none): a name this version does not know is
     * gold, or teal when the other home is gold.
     */
    fun shown(stored: String?, home: Int, other: String?): String {
        val c = stored ?: byDefault(home)
        if (c in ALL) return c
        return if (other == GOLD) TEAL else GOLD
    }

    /** The colour's name for a person, in their language. */
    fun shownName(colour: String): String = when (colour) {
        TEAL -> tr("Teal")
        "blue" -> tr("Blue")
        "violet" -> tr("Violet")
        "magenta" -> tr("Magenta")
        "red" -> tr("Red")
        "green" -> tr("Green")
        "grey" -> tr("Grey")
        else -> tr("Gold")
    }

    /** A new home's colour: the first of the eight that [taken] is not. */
    fun firstFree(taken: String?): String = ALL.first { it != taken }
}

/** One value of a home colour: 0xRRGGBB in light and in dark. */
class T(val light: Int, val dark: Int) { fun of(dark: Boolean) = if (dark) this.dark else light }

/**
 * A home colour's values (docs/APP-UI.md "Homes": "The colour is the app's
 * colour"), the same numbers as apple/Shared/UI/Common.swift `Palette`:
 * the accent, text on it, and the surfaces and outlines tinted with it.
 * Gold is what the app always had; each of the others is the same set
 * turned to its hue at the same luminance, so text on the accent keeps
 * gold's contrast (4.5:1 is the floor; [contrast] is what the tests check).
 */
class HomeTones(val primary: T, val onPrimary: T, val primaryContainer: T, val onPrimaryContainer: T, val surface: T, val onSurface: T,
                val onSurfaceVariant: T, val outlineVariant: T, val surfaceContainer: T, val surfaceContainerHigh: T) {
    companion object {
        private val all = mapOf(
        "gold" to HomeTones(T(0x7D581D, 0xE9C088), T(0xFFF8F2, 0x563B0F), T(0xFFCC85, 0x6A4D20), T(0x644206, 0xFFDEB4), T(0xFFF8F4, 0x120D08), T(0x3A3125, 0xF3E3D1), T(0x695D4F, 0xB7A998), T(0xBEB09F, 0x514639), T(0xFAECDD, 0x1F1810), T(0xF5E6D6, 0x261E15)),
        "teal" to HomeTones(T(0x206967, 0x69D8D4), T(0xE9FDFD, 0x124846), T(0x1AECE5, 0x225B59), T(0x0B524F, 0x85F5F1), T(0xEAFDFD, 0x080F0F), T(0x253535, 0xC8EDEB), T(0x4E6362, 0x95B0B0), T(0x9CB8B7, 0x384B4B), T(0xD2F5F4, 0x101B1B), T(0xCDEFEE, 0x142221)),
        "blue" to HomeTones(T(0x2A5FA5, 0xADC9EE), T(0xF6FAFF, 0x174075), T(0xBAD7FD, 0x2C5387), T(0x0D4792, 0xD2E5FE), T(0xF6FAFF, 0x0A0E14), T(0x2A3340, 0xDBE7F5), T(0x55606F, 0xA0ACBC), T(0xA7B3C3, 0x3E4957), T(0xE6EFFB, 0x131A23), T(0xDFE9F6, 0x18202A)),
        "violet" to HomeTones(T(0x753EC9, 0xD2BEF0), T(0xFBF8FF, 0x512297), T(0xE0CCFC, 0x653AA5), T(0x5A16C1, 0xEADEFD), T(0xFBF8FF, 0x110C18), T(0x372E45, 0xEAE2F6), T(0x655A75, 0xB1A7BF), T(0xB8AEC6, 0x4D435C), T(0xF2ECFB, 0x1D1628), T(0xEDE5F7, 0x241C2F)),
        "magenta" to HomeTones(T(0xA13183, 0xECB7DE), T(0xFEF7FC, 0x711D5B), T(0xFAC5EC, 0x86326F), T(0x871368, 0xFCD9F3), T(0xFEF7FC, 0x150B12), T(0x402C3B, 0xF4E0EF), T(0x705869, 0xBCA4B6), T(0xC3ABBD, 0x574151), T(0xFAE9F6, 0x24141F), T(0xF6E3F1, 0x2B1A26)),
        "red" to HomeTones(T(0xA93830, 0xEEBAB7), T(0xFFF8F7, 0x78211B), T(0xFCC8C5, 0x8C3731), T(0x901910, 0xFDDBD9), T(0xFFF8F7, 0x160B0A), T(0x422D2C, 0xF5E1DF), T(0x715958, 0xBDA6A4), T(0xC4ADAB, 0x594241), T(0xFBEBE9, 0x241514), T(0xF7E4E3, 0x2C1B1A)),
        "green" to HomeTones(T(0x246C33, 0x80DA92), T(0xEEFDF1, 0x154A1F), T(0x6AEE84, 0x255D30), T(0x0E551C, 0xA6F5B6), T(0xEEFDF1, 0x08100A), T(0x263629, 0xCEEDD4), T(0x506454, 0x98B19D), T(0x9FB8A4, 0x3A4C3D), T(0xD9F5DF, 0x101C13), T(0xD3F0D8, 0x152218)),
        "grey" to HomeTones(T(0x5C5F66, 0xC5C7CB), T(0xF9F9FA, 0x3E4045), T(0xD2D5D9, 0x505257), T(0x454950, 0xE2E3E6), T(0xF9F9FA, 0x0E0E0E), T(0x323234, 0xE5E5E7), T(0x5E5F60, 0xAAABAD), T(0xB1B2B4, 0x474849), T(0xEDEEEF, 0x19191A), T(0xE8E8EA, 0x1F1F20)),
        )

        /** The values of [colour]; gold's for a name this version does not know. */
        fun of(colour: String): HomeTones = all[colour] ?: all.getValue(HomeColour.GOLD)

        /** The WCAG contrast of two 0xRRGGBB colours, 1 to 21. */
        fun contrast(a: Int, b: Int): Double {
            fun lin(c: Int): Double { val v = c / 255.0; return if (v <= 0.03928) v / 12.92 else Math.pow((v + 0.055) / 1.055, 2.4) }
            fun lum(c: Int) = 0.2126 * lin((c shr 16) and 0xFF) + 0.7152 * lin((c shr 8) and 0xFF) + 0.0722 * lin(c and 0xFF)
            val (hi, lo) = lum(a).let { x -> lum(b).let { y -> if (x > y) x to y else y to x } }
            return (hi + 0.05) / (lo + 0.05)
        }

        /** [a] with [t] of the way to [b], each channel. */
        fun mix(a: Int, b: Int, t: Double): Int {
            fun ch(shift: Int) = (((a shr shift) and 0xFF) + (((b shr shift) and 0xFF) - ((a shr shift) and 0xFF)) * t).toInt().coerceIn(0, 255)
            return (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
        }
    }
}

/**
 * The names kept in each home (APP-PROTOCOL.md "Where a home is"), as the
 * Android and desktop stores write them: what "Moving in" takes from the
 * root into `homes/0`. Everything else at a root stays there.
 */
/** (+) refused while something of the vault in front is in progress. */
val ADD_BUSY: String get() = tr("Finish what is open in Vulti first")
/** (+) refused: what is left of a deleted vault could not be removed. */
val ADD_NOT_CLEARED: String get() = tr("Vulti could not clear the old vault. Restart Vulti and try again.")
/** "Remove this vault", on the locked home of a vault never opened here: the question, and its buttons are Remove and Cancel. */
val REMOVE_UNOPENED: String get() = tr("Remove this vault")
val REMOVE_UNOPENED_ASK: String get() = tr("Remove this vault from this device? It was never opened here.")

/** A (+) run saved a vault's share here and could not finish: the vault is kept, and the next unlock finishes it. */
val SAVE_UNFINISHED: String get() = tr("Vulti could not finish saving this vault here. Unlock it to finish.")

/** Delete vault, when the vault's home also holds logins shared with this device: they go with it. */
val SHARED_GO_TOO: String get() = tr("Logins shared with this device are removed too.")

object HomeNames {
    val PER_HOME = listOf(
        "slots", "no-vault", "blobs", "main.vault", "quick.bin", "quick-decoy.bin", "quick-memo.bin",
        "inbox", "inbox-done.txt", "inbox.log", "activity.bin", "activity-peers.json", "uses.bin", "locked-recent.bin",
        "main.roster", "main.log", "peers.json", "owner-keys.json", "device.bin",
        "member", "member.json", "passkeys.json", "app-links.bin")
    const val HOMES = "homes"
    const val FRONT = "front"
    const val INFO = "home.json"
    const val NEW = "new"
    /**
     * `homes/moved`, plain and empty: the move into homes has run on this
     * root to its end (no move failed), and never runs again. What a
     * per-home name still holds at the root after that is left where it is:
     * it is never moved into, or read as, a home. It goes when the vault of
     * `homes/0` is deleted.
     */
    const val MOVED = "moved"
    /**
     * `homes/removing`, plain: `<n> <hex id>`, the number of the home whose
     * folder is being removed and an id made for that removal, which is
     * also in the doomed folder, as `homes/<n>/removing`. There until the
     * folder is gone; a start finishes it, and removes only a folder that
     * holds that id: one made under the number since is never taken for it.
     * Anything else in the note (a number alone, as an earlier build wrote)
     * is dropped, with nothing removed. Also the name of the file in the
     * folder.
     */
    const val REMOVING = "removing"
    /** Where "Set aside" puts a root `slots` the move left: kept, never read. */
    const val ASIDE = "slots.aside"
}

/**
 * The folders. Implementations only move files: which home is made, kept or
 * removed is decided in [Homes]. Every home's store of one device shares one
 * lock, so [DeviceStore.level] levels the files of every home in one pass.
 */
interface HomeFiles {
    /**
     * At start, before anything else reads storage. First a removal that
     * was cut short is finished ([remove]). Then moving in, while
     * `homes/moved` is not there: each per-home name at the root moves into
     * `homes/0` when `homes/0` has no such name. When it has one, nothing at
     * the root is ever deleted or replaced: of a directory on both sides,
     * each child the home's copy lacks moves in (nested directories the
     * same way), a child both have stays at the root, and the root's
     * directory is removed only once it is empty; a plain file on both
     * sides stays at the root. Every name is tried. When no move failed (a
     * name left because the home has it is not a failure) `homes/moved` is
     * written, and nothing at the root is moved again; a failed move writes
     * no mark, and is thrown after the rest: the next start tries again.
     * No home folder is ever renamed.
     */
    fun moveIn()
    /**
     * After [moveIn], "storage unread": the root still has a `slots` that
     * holds a file at any depth (it may be a vault's key share), or that
     * cannot be listed, or that is not a directory. [Homes] then writes
     * nothing (no fillers, no `no-vault`), says no home is without a vault,
     * adds no home and opens no slot ([STORAGE_PROBLEM]).
     */
    fun stuck(): Boolean = false
    /**
     * The way out of [stuck] once the move has run to its end
     * (`homes/moved` is there): the root's `slots` is renamed `slots.aside`
     * (a number added if that is taken). Nothing is deleted and nothing
     * reads it again. False: the move has not run to its end, or the rename
     * failed.
     */
    fun setAside(): Boolean = false
    /** [setAside] can be offered: [stuck], and `homes/moved` is there. */
    fun canSetAside(): Boolean = false
    /**
     * `homes/<home>` is a home: the folder is there with its `slots` or the
     * (+) mark `new`. A bare folder (a late write of a removed home could
     * leave one) is not.
     */
    fun has(home: Int): Boolean
    /** The store over `homes/<home>`; the folder is made if it is not there. */
    fun open(home: Int): DeviceStore
    /**
     * A vault's home is deleted: an id is written in the folder
     * (`homes/<home>/removing`) and noted with the number in
     * `homes/removing`, then the folder and everything in it goes, then
     * the note. With home 0 go every per-home name still at the root and
     * `slots.aside` (they were that vault's), and `homes/moved` is written.
     * When the note cannot be written (a full disk) the folder goes without
     * one. Never fails. False: something of the home is still on the disk.
     */
    fun remove(home: Int): Boolean
    /**
     * A home is being made under [home] (by (+), or the empty homes/0 after
     * the only vault was deleted): a removal still noted for that number is
     * over, whatever it left. Never fails.
     */
    fun made(home: Int) {}
    /** The folder of a home that holds no vault (a (+) run not kept, a bare folder) and everything in it; nothing else. */
    fun drop(home: Int)
    /** `front`, plain: "0" or "1". */
    fun loadFront(): ByteArray?
    fun saveFront(bytes: ByteArray)
    /** `homes/<home>/home.json`. */
    fun loadInfo(home: Int): ByteArray?
    fun saveInfo(home: Int, bytes: ByteArray)
    /** The plain file `new` in a home made by (+) that holds no vault yet. */
    fun isNew(home: Int): Boolean
    /** On: the mark, empty (no list of fillers yet). */
    fun setNew(home: Int, on: Boolean)
    /** The names of the fillers the new home was made with, written into its `new` mark, one per line. */
    fun noteFillers(home: Int, names: List<String>)
    /** Those names; null with no readable list (no mark, an empty one, or one that cannot be read). */
    fun newFillers(home: Int): List<String>?
}

/** One home: its number, its files, its vault and decoy ([vaults]) and its locked features ([quick]). */
class Home internal constructor(val number: Int, val files: DeviceStore, val vaults: Vaults, val quick: QuickTier)

/**
 * The device's homes. Made once per process, at start, before anything
 * reads storage: it moves a device from before homes in and finishes a
 * (+) run, a delete or a move that was cut short.
 */
class Homes(
    private val files: HomeFiles,
    private val key: DeviceKeyProvider,
    /** The quick tier of a home's [Vaults]: the same device key, Get limit and name for every home. */
    private val tier: (Vaults) -> QuickTier,
) {
    private val lock = Any()
    /** [HomeFiles.stuck]: nothing is written, added or opened until [retryStorage] (or a start) finds storage whole. */
    @Volatile var stuck: Boolean = false
        private set
    @Volatile private var homes: List<Home> = emptyList()
    @Volatile private var frontNumber = 0

    /** Told (any thread) when a home was added, kept, removed, came to the front or changed colour. */
    val listeners = CopyOnWriteArrayList<() -> Unit>()
    private fun tell() = listeners.forEach { try { it() } catch (_: Exception) {} }

    init {
        synchronized(lock) {
            stuck = !movedIn()
            if (stuck) load() else settle()
        }
    }

    /** The move into homes, run (again): true when nothing of a vault is left at the root. A move that failed is not a device with nothing. */
    private fun movedIn(): Boolean {
        try { files.moveIn() } catch (_: Exception) {}
        return try { !files.stuck() } catch (_: Exception) { false }
    }

    /** What a start does once storage is whole. */
    private fun settle() {
        // A (+) run that did not end with a vault: nothing of it stays. One that saved its vault and
        // was cut short before the mark went is kept: the mark goes, the front stays as it was.
        // (What cannot be written or removed now, a full disk or a file in use, never stops the start: it is tried at the next.)
        for (n in 0..1) try {
            if (files.has(n) && files.isNew(n)) { if (newHoldsVault(n)) files.setNew(n, false) else files.drop(n) }
        } catch (_: Exception) {}
        // (A home stays under its number: the one vault of a device may be in homes/1.)
        load()
        for (h in homes) try {
            if (files.loadInfo(h.number) == null) files.saveInfo(h.number, HomeColour.toBytes(colourNow(h.number)))
        } catch (_: Exception) {}
        frontNumber = readFront()
    }

    /**
     * The new home (its `new` mark is there) holds a vault: its slots hold
     * a file that is not one of the fillers it was made with (their names
     * are in the mark, one per line), or its public bytes are there. With
     * no readable list: its slots hold a file and its vault's public
     * bytes' file exists.
     */
    private fun newHoldsVault(n: Int): Boolean = try {
        val store = files.open(n)
        // Under the lock its vault files are written under ([Vaults.unsave]): the slots and the list are read as one.
        synchronized(homes.firstOrNull { it.number == n }?.files ?: store) {
            val made = files.newFillers(n)
            if (made != null) store.loadMain()?.isNotEmpty() == true || store.slotNames().any { it !in made }
            // (Public bytes that hold something keep it whatever its slots: never a vault lost to a rule.)
            else store.loadMain()?.let { it.isNotEmpty() || store.slotNames().isNotEmpty() } == true
        }
    } catch (_: Exception) { true }

    /**
     * [stuck]: the move is tried again (Try again, and when the app comes to
     * the front). True once storage is whole: the start is then finished as
     * it would have been.
     */
    fun retryStorage(): Boolean {
        val ok = synchronized(lock) {
            if (!stuck) return true
            if (!movedIn()) false
            else {
                stuck = false
                homes.forEach { it.vaults.blocked = false }
                settle()
                true
            }
        }
        if (ok) tell()
        return ok
    }

    /** [stuck], and the move has run to its end: "Set aside" is offered beside Try again. */
    val canSetAside: Boolean get() = stuck && try { files.canSetAside() } catch (_: Exception) { false }

    /**
     * "Set aside": the slots the move left at the root are renamed out of
     * the way (kept, never read), and the start is finished as
     * [retryStorage] does. False: nothing was set aside, or storage is
     * still not whole.
     */
    fun setAside(): Boolean {
        synchronized(lock) {
            if (!stuck) return true
            if (!try { files.setAside() } catch (_: Exception) { false }) return false
        }
        return retryStorage()
    }

    /** [slots]: with its slots and fillers now. Not at start: the app makes home 0's after its identity key ([Vaults.ensureSlots]). */
    private fun make(n: Int, slots: Boolean = false): Home {
        val store = GatedStore(files.open(n))
        val v = Vaults(store, key, n)
        v.others = { othersOf(n) }
        v.holder = { peer -> holderOf(n, peer) }
        v.blocked = stuck
        if (slots) v.ensureSlots()
        return Home(n, store, v, tier(v))
    }

    private fun othersOf(n: Int): List<ByteArray> = homes.filter { it.number != n }.mapNotNull { it.vaults.homeVault() }

    /** The vaults of the homes other than [n] that [peer] is a device of, by mark. */
    private fun holderOf(n: Int, peer: ByteArray): List<String> = homes.filter { it.number != n }.mapNotNull { it.vaults.ownIfWith(peer) }

    /**
     * Called before a home's objects stop being the home's (its vault is
     * deleted), with the homes that go, outside
     * this object's lock: the app ends their workers here ([AutoSync.end])
     * and forgets what it keyed by a home's number. Their stores are shut
     * right after, whatever is still running ([GatedStore]).
     */
    val leaving = java.util.concurrent.CopyOnWriteArrayList<(List<Home>) -> Unit>()

    private fun shut(h: Home) { (h.files as? GatedStore)?.gate?.shut() }

    /**
     * Where a member's ask is answered from: the home that holds the ask and
     * nothing else (SPEC.md 6.30, "Homes"). [vault] is the open vault only if
     * it is that home's own (never the other home's, never a decoy); with it
     * null the home's quick tier answers. Null: that home is gone, or is no
     * longer the vault the ask was of: "No code here".
     */
    class AskFrom(val home: Home, val vault: VaultSession?) {
        /**
         * Send code, after the user check, and the home's quick tier
         * approved when [vault] is null: the code from this home and no
         * other, through this home's sync and no other ([sync] is the
         * device's). The open vault's own secret; locked, this device's
         * piece joined with one another device sent; with none yet, this
         * device's piece goes to the vault's other devices. Blocks.
         */
        fun answer(sync: AutoSync, ask: MemberAsk): AskAnswer {
            val v = vault
            if (v != null) {
                val t = v.contents.entries.firstOrNull {
                    !it.deleted && it.username == ask.username && it.totp != null && siteKey(it.host) == siteKey(ask.host)
                }?.totp
                return t?.let { sync.giveCodeOf(ask.id, it, home = home.number) }?.let { AskAnswer.Given(it) } ?: AskAnswer.None
            }
            val quick = home.quick
            val theirs = sync.askPiece(ask.id, home.number)
            if (theirs != null) {
                val t = try { quick.codeWith(ask.host, ask.username, theirs) } catch (e: Exception) { null }
                return t?.let { sync.giveCodeOf(ask.id, it, home = home.number) }?.let { AskAnswer.Given(it) } ?: AskAnswer.None
            }
            val mine = try { quick.lookup(ask.host).firstOrNull { it.username == ask.username && it.totp?.secret?.isNotEmpty() == true }?.totp } catch (e: Exception) { null }
            return when {
                mine == null -> AskAnswer.None
                // Kept on one device: whole here.
                mine.piece.toInt() == 0 -> sync.giveCodeOf(ask.id, mine, home = home.number)?.let { AskAnswer.Given(it) } ?: AskAnswer.None
                else -> AskAnswer.Piece(sync.sendAskPiece(ask.id, mine, home.number))
            }
        }
    }

    /** What [AskFrom.answer] did. */
    sealed class AskAnswer {
        /** The code went to the member: the ask closes. */
        class Given(val code: GivenCode) : AskAnswer()
        /** No code here for this login. */
        object None : AskAnswer()
        /** This device's piece went ([sent]) to the vault's other devices, one of which sends the code. */
        class Piece(val sent: Boolean) : AskAnswer()
    }

    fun askFrom(ask: MemberAsk, open: VaultSession?): AskFrom? {
        val h = homes.firstOrNull { it.number == ask.home } ?: return null
        val mine = h.vaults.homeVault() ?: return null
        if (ask.mark != null && ask.mark != vaultMark(mine)) return null
        val v = open?.takeIf { !it.isLocked && !it.isDecoy && it.homeVaults === h.vaults && it.vaultBytes.contentEquals(mine) }
        return AskFrom(h, v)
    }

    /** Reads the folders again; a home that is still there keeps its objects (an open vault's slots are of them). */
    private fun load() {
        val old = homes
        // The homes that are there, by number. A device always has one: with none it is home 0.
        val there = (0..1).filter { files.has(it) }
        // (No home at all: home 0 is made, and a removal still noted for that number is over.)
        if (there.isEmpty()) files.made(0)
        homes = there.ifEmpty { listOf(0) }.map { n -> old.firstOrNull { it.number == n } ?: make(n) }
    }

    /** `front`; missing, or naming a home that is not there: the home there is, the lower number of two. */
    private fun readFront(): Int {
        val n = try { files.loadFront()?.toString(Charsets.UTF_8)?.trim()?.toIntOrNull() } catch (_: Exception) { null }
        return if (n != null && homes.any { it.number == n }) n else homes.firstOrNull()?.number ?: 0
    }

    /** One or two, the lower number first. */
    val all: List<Home> get() = homes

    /** The home in front, then the other. */
    val frontFirst: List<Home> get() = homes.sortedBy { if (it.number == frontNumber) 0 else 1 }

    val two: Boolean get() = homes.size == 2

    /** The home in front: what the locked home, Unlock, Get, Add and a locked save act on. */
    val front: Home get() = homes.firstOrNull { it.number == frontNumber } ?: homes.first()

    /** The home that is not in front, or null with one home. */
    val other: Home? get() = homes.firstOrNull { it.number != front.number }

    fun home(number: Int): Home? = homes.firstOrNull { it.number == number }

    /** The home whose files [vaults] reads. */
    fun of(vaults: Vaults): Home? = homes.firstOrNull { it.vaults === vaults }

    /** The home whose vault has [mark] ([vaultMark]), or null. */
    fun withMark(mark: String): Home? = homes.firstOrNull { h -> h.vaults.homeVault()?.let { vaultMark(it) } == mark }

    /**
     * [number] comes to the front and `front` is written. The caller has
     * locked an open vault first (as Lock does). False: no such home.
     */
    fun bringToFront(number: Int): Boolean {
        synchronized(lock) {
            if (homes.none { it.number == number }) return false
            if (frontNumber == number) return true
            // Something of the home in front is up outside the app: it stays in front until that is done.
            if (holds.get() > 0) return false
            frontNumber = number
            try { files.saveFront(number.toString().toByteArray(Charsets.UTF_8)) } catch (_: Exception) {}
        }
        tell()
        return true
    }

    private val holds = java.util.concurrent.atomic.AtomicInteger()

    /** [hold]s out now: [bringToFront] refuses. */
    val held: Boolean get() = holds.get() > 0

    /**
     * Something of the home in front is in progress where the app cannot
     * see it end (a sheet outside the app, a system dialog over one): until
     * [Hold.close], no other home comes to the front. The app refuses the
     * switch itself for what it can see (a flow, a user check, a setup).
     */
    fun hold(): Hold { holds.incrementAndGet(); return Hold() }

    inner class Hold : AutoCloseable {
        private val open = java.util.concurrent.atomic.AtomicBoolean(true)
        override fun close() { if (open.getAndSet(false)) holds.decrementAndGet() }
    }

    // ------------------------------------------------------ finding the vault

    /**
     * What a scanned code's name found (APP-PROTOCOL.md "Finding the vault"):
     * the [home], what the name located there ([at], the caller's to close),
     * and whether a home [known] the code: its real slot answered, or its
     * roster has the showing device.
     */
    class Found(val home: Home, val at: Located, val known: Boolean)

    /**
     * A scanned unlock or Add device code, after the one user check: [name]
     * is looked up in the home in front, then in the other (two key
     * operations each). A home whose real slot holds a vault is the one
     * (both do, two vaults of one name: the one whose roster has [identity],
     * else the one in front).
     * Otherwise the homes whose roster has [identity] (the offer's, the
     * P-256 half): the one in front if it is among them, else the other.
     * No home has it: the front home's answer, as a device with one home
     * gives. The join then checks the pin and the vault as always: this is
     * only a lookup.
     */
    fun find(name: String, identity: ByteArray?): Found {
        val located = ArrayList<Pair<Home, Located>>()
        try {
            for (h in frontFirst) located.add(h to h.vaults.locate(name))
        } catch (e: Throwable) {
            located.forEach { try { it.second.close() } catch (_: Exception) {} }
            throw e
        }
        fun knows(h: Home, at: Located): Boolean {
            if (identity == null) return false
            val roster = at.slot.state?.roster ?: try { h.vaults.mainRoster()?.roster } catch (_: Exception) { null }
            return roster?.values?.any { Pins.same(it, identity) } == true
        }
        val reals = located.filter { (_, at) -> at.hasVault && !at.isDecoy }
        val real = reals.firstOrNull { (h, at) -> knows(h, at) } ?: reals.firstOrNull()
        val byRoster = if (real != null) null else located.firstOrNull { (h, at) -> knows(h, at) }
        val pick = real ?: byRoster ?: located.first()
        located.forEach { if (it !== pick) try { it.second.close() } catch (_: Exception) {} }
        return Found(pick.first, pick.second, real != null || byRoster != null)
    }

    // ---------------------------------------------------------------- colour

    private fun colourNow(number: Int): String {
        val other = (1 - number).takeIf { o -> homes.any { it.number == o } }
        val otherShown = other?.let { o -> HomeColour.stored(files.loadInfo(o)).let { s -> if (s == null || s in HomeColour.ALL) s ?: HomeColour.byDefault(o) else null } }
        val mine = HomeColour.shown(HomeColour.stored(try { files.loadInfo(number) } catch (_: Exception) { null }), number, otherShown)
        // Two homes never show one colour (two files written by hand, or two unknown names).
        // (The one with no colour of its own gives way; with both or neither, home 1.)
        val own = HomeColour.stored(try { files.loadInfo(number) } catch (_: Exception) { null }) != null
        val others = other?.let { HomeColour.stored(try { files.loadInfo(it) } catch (_: Exception) { null }) } != null
        val gives = if (own != others) !own else number == 1
        return if (otherShown != null && mine == otherShown && gives) HomeColour.firstFree(otherShown) else mine
    }

    /** The colour [number] is drawn in: one of [HomeColour.ALL]. */
    fun colour(number: Int): String = try { colourNow(number) } catch (_: Exception) { HomeColour.byDefault(number) }

    /** The colour picker: false when the other home has [colour], or it is not one of the eight. This device only. */
    fun setColour(number: Int, colour: String): Boolean {
        synchronized(lock) {
            if (colour !in HomeColour.ALL || homes.none { it.number == number }) return false
            if (homes.any { it.number != number && colourNow(it.number) == colour }) return false
            files.saveInfo(number, HomeColour.toBytes(colour))
        }
        tell()
        return true
    }

    // ------------------------------------------------------- the second home

    /** (+) is offered: one home, and it holds a vault. */
    val canAdd: Boolean get() = !stuck && homes.size == 1 && !homes[0].vaults.hasNoVault() && homes[0].vaults.hasVault()

    /** The home (+) made and no vault was saved in yet, or null. */
    val adding: Home? get() = homes.firstOrNull { files.isNew(it.number) }

    /**
     * (+): the home this device does not have (`homes/1`, or `homes/0` when
     * the vault here is in `homes/1`) with its slots and fillers, a colour
     * the other does not have, marked new. It is not in front: the run uses
     * the returned home's store. Null when there are two homes already.
     */
    fun addSecond(): Home? {
        val made = synchronized(lock) {
            if (stuck || homes.size != 1) return null
            val n = 1 - homes[0].number
            files.drop(n) // a bare folder left there is not a home: nothing of it is kept
            files.made(n)
            val store = GatedStore(files.open(n))
            files.setNew(n, true)
            files.saveInfo(n, HomeColour.toBytes(HomeColour.firstFree(colourNow(homes[0].number))))
            val v = Vaults(store, key, n)
            v.others = { othersOf(n) }
            v.holder = { peer -> holderOf(n, peer) }
            v.ensureSlots()
            // Its fillers by name: a slot file that is not one of them is a vault's (see [newHoldsVault]).
            files.noteFillers(n, store.slotNames())
            v.refilled = { if (files.isNew(n)) files.noteFillers(n, store.slotNames()) }
            Home(n, store, v, tier(v)).also { h -> homes = (homes + h).sortedBy { it.number } }
        }
        tell()
        return made
    }

    /**
     * [home] is the one (+) made and it holds a vault, by the rule a start
     * uses: its vault's public bytes are there, or its slots hold a file
     * that is not one of the fillers it was made with (a share was saved
     * and the public bytes were not written). Such a home is never removed.
     */
    fun newHoldsVault(home: Home): Boolean = synchronized(lock) {
        homes.any { it === home } && files.isNew(home.number) && newHoldsVault(home.number)
    }

    /** Under the lock: the new home [n] stays, and comes to the front. */
    private fun keepLocked(n: Int) {
        files.setNew(n, false)
        frontNumber = n
        try { files.saveFront(n.toString().toByteArray(Charsets.UTF_8)) } catch (_: Exception) {}
    }

    /**
     * A vault was saved in the new home: it stays and comes to the front.
     * Also when only its share was saved and its public bytes were not
     * ([newHoldsVault]): the next unlock writes them. False when [home] is
     * not the new one or holds no vault (it is then removed, as
     * [discardNew] does).
     */
    fun keepNew(home: Home): Boolean {
        val kept = synchronized(lock) {
            val n = home.number
            if (homes.size != 2 || homes.none { it === home } || !files.isNew(n)) return false
            if (!home.vaults.hasVault() && !newHoldsVault(n)) false
            else { keepLocked(n); true }
        }
        if (!kept) discardNew()
        tell()
        return kept
    }

    /**
     * Cancel or a failure of the (+) run: the new home's folder is removed.
     * Never one that holds a vault ([newHoldsVault]): a share saved in it
     * may be the only thing this device has of a vault whose other devices
     * already count it in. That home is kept instead, as [keepNew] does,
     * and this returns false. True: the new home is gone (or there was
     * none).
     */
    fun discardNew(): Boolean {
        val gone = synchronized(lock) {
            if (homes.size != 2) return true
            val h = homes.firstOrNull { files.isNew(it.number) } ?: return true
            val n = h.number
            if (newHoldsVault(n)) { keepLocked(n); false }
            else {
                forget(h)
                // From here nothing made for it writes; then looked at once more, with every write that was under way landed.
                shut(h)
                if (newHoldsVault(n)) {
                    // A share was saved as the run was being ended: the home stays, with objects made anew over its files.
                    homes = homes.map { if (it === h) make(n) else it }
                    keepLocked(n)
                    false
                } else {
                    // Its gate is shut: it is no home of this device from here, whether or not its folder goes at once
                    // (what is left of an unremovable one is no home at the next start either: nothing was saved in it).
                    homes = homes.filter { it !== h }
                    if (frontNumber == n) frontNumber = homes[0].number
                    try { files.drop(n) } catch (_: Exception) {}
                    true
                }
            }
        }
        tell()
        return gone
    }

    private fun forget(h: Home) {
        Recents.dropAll(h.files)
        HeldLog.forget(h.files)
    }

    // ---------------------------------------------------------------- delete

    /** The last [delete] could not take everything of its home off the disk: the person is told. */
    @Volatile var leftover = false
        private set

    /**
     * Delete vault, from the vault or its decoy: [home]'s folder goes, with
     * both slots, every file beside them and its blobs. [open] are the
     * unlocked session's slots, closed here. The other home, if any, stays
     * where it is, under its own number, with its objects, and comes to
     * the front (`front` is written with its number). With none, `homes/0`
     * is made, empty, with `no-vault` and fresh fillers. No folder is ever
     * renamed: a path made for one home never comes to name the other's
     * files, so whatever of the deleted home still runs past its gate can
     * only write where a removed folder was. Returns the home now in front.
     */
    fun delete(home: Home, vararg open: Slot?): Home {
        leftover = false
        open.forEach { try { it?.close() } catch (_: Exception) {} }
        // The home whose objects go: the deleted one.
        val going = synchronized(lock) {
            if (homes.none { it === home }) return front
            listOf(home)
        }
        leaving.forEach { try { it(going) } catch (_: Exception) {} }
        synchronized(lock) {
            if (homes.none { it === home }) return front
            forget(home)
            // From here nothing made for the home reads or writes its folder.
            shut(home)
            leftover = !files.remove(home.number)
            val rest = homes.filter { it !== home }
            if (rest.isEmpty()) {
                // (The list is never empty, for whoever reads it from another thread meanwhile.)
                // Whatever is at homes/0 now is not a home: a bare folder, or what the removal could not take yet.
                try { files.drop(0) } catch (_: Exception) {}
                // A home is made under that number: no removal noted for it outlives this, whatever the drop did.
                files.made(0)
                val h = make(0, slots = true)
                files.saveInfo(0, HomeColour.toBytes(HomeColour.GOLD))
                h.files.setNoVaultMark(true)
                homes = listOf(h)
            } else homes = rest
            frontNumber = homes[0].number
            try { files.saveFront(frontNumber.toString().toByteArray(Charsets.UTF_8)) } catch (_: Exception) {}
        }
        tell()
        return front
    }

    /** Every unlock, real or decoy, in any home, leaves the same trace in the files of all of them. */
    fun level() = front.vaults.level()
}
