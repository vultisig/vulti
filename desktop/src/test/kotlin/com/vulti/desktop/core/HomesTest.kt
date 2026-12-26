// Homes on the desktop (docs/SPEC.md 6.37, docs/APP-PROTOCOL.md "Homes"):
// the move of a computer from before homes into store/homes/0, a second
// home on disk, the reminder over every home, delete (no folder renamed); the
// browser's fields with two vaults; and the model's (+), colour, switch
// and delete.
package com.vulti.desktop.core

import com.vulti.desktop.platform.dev.SoftwareDeviceKey
import com.vulti.engine.HomeColour
import com.vulti.engine.Homes
import com.vulti.engine.Json
import com.vulti.engine.JsonObject
import com.vulti.engine.Outcome
import com.vulti.engine.QuickTier
import com.vulti.engine.Vaults
import uniffi.vulti_ffi.Credential
import uniffi.vulti_ffi.FoundLogin
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.name
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val WINDOWS = System.getProperty("os.name").startsWith("Windows")

class DesktopHomesTest {
    private val root: Path = Files.createTempDirectory("vh").resolve("store")
    private val key = SoftwareDeviceKey.ephemeral()
    private fun homes(files: DesktopHomes = DesktopHomes(root)) = Homes(files, key) { v -> QuickTier(v, key, 5_000) }
    private fun names(dir: Path) = Files.list(dir).use { s -> s.map { it.name }.toList().toSet() }
    private fun colour(home: Int) = HomeColour.stored(Files.readAllBytes(root.resolve("homes/$home/home.json")))

    /** A computer from before homes: everything at the root of the store. */
    private fun flat(): Pair<ByteArray, Int> {
        val s = DesktopStore.flat(root)
        Vaults(s, key).ensureSlots()
        val main = byteArrayOf(3, 1, 4)
        s.saveMain(main)
        s.addInbox(Vaults.inboxMark(main) + byteArrayOf(7))
        s.saveQuick(byteArrayOf(5, 5))
        s.writeBlob("cd".repeat(32), byteArrayOf(9, 9, 9))
        s.saveTailcat(byteArrayOf(1, 1))
        Files.write(root.resolve("unknown-later-file"), byteArrayOf(2))
        return main to s.slotFiles().size
    }

    @Test fun aComputerFromBeforeHomesMovesIntoHomeZero() {
        val (main, slots) = flat()
        assertEquals(1, DesktopHomes.unsyncedSaves(root).size, "before the move the reminder reads the root")
        val h = homes()
        // Each home's names are under homes/0; the device's stay at the root.
        assertEquals(setOf("homes", "tailcat.json", "unknown-later-file"), names(root) - setOf("front"), "what stays at the root")
        assertTrue(names(root.resolve("homes/0")).containsAll(setOf("slots", "blobs", "main.vault", "quick.bin", "inbox", "home.json")))
        assertFalse(root.resolve("homes/1").isDirectory())
        val s = store(h.front)
        assertEquals(0, h.front.number)
        assertContentEquals(main, s.loadMain())
        assertContentEquals(byteArrayOf(5, 5), s.loadQuick())
        assertContentEquals(byteArrayOf(9, 9, 9), s.readBlob("cd".repeat(32)))
        assertContentEquals(byteArrayOf(1, 1), s.loadTailcat(), "one tailcat identity for the computer, kept at the root")
        assertEquals(slots, s.slotFiles().size)
        assertEquals(1, s.inbox().size)
        assertEquals("gold", colour(0))
        assertEquals("gold", h.colour(0))
        assertEquals(1, DesktopHomes.unsyncedSaves(root).size, "after it, the home")
        // The next start finds it moved and changes nothing.
        val before = names(root.resolve("homes/0"))
        val again = homes()
        assertEquals(before, names(root.resolve("homes/0")))
        assertContentEquals(main, again.front.vaults.homeVault())
    }

    @Test fun aMoveCutShortIsFinishedAtTheNextStart() {
        flat()
        // Half moved: slots and the vault's file are in homes/0, the rest still at the root; a leftover of a write.
        Files.createDirectories(root.resolve("homes/0"))
        Files.move(root.resolve("slots"), root.resolve("homes/0/slots"))
        Files.move(root.resolve("main.vault"), root.resolve("homes/0/main.vault"))
        Files.createDirectories(root.resolve("homes/abc.tmp"))
        val h = homes()
        assertEquals(setOf("homes", "tailcat.json", "unknown-later-file"), names(root) - setOf("front"))
        assertEquals(setOf("0", "moved"), names(root.resolve("homes")), "the leftover is gone; the move is marked done")
        assertContentEquals(byteArrayOf(3, 1, 4), h.front.vaults.homeVault())
        assertEquals(1, store(h.front).inbox().size)
    }

    /** The move never deletes or replaces: a real slot at the root joins the fillers home 0 already has; a file both have stays at the root. */
    @Test fun whatTheRootStillHasIsMergedInNeverDeleted() {
        Files.createDirectories(root.resolve("slots/deep"))
        Files.write(root.resolve("slots/real"), byteArrayOf(7, 7, 7))
        Files.write(root.resolve("slots/deep/more"), byteArrayOf(8))
        Files.createDirectories(root.resolve("inbox"))
        Files.write(root.resolve("inbox/kept"), byteArrayOf(4))
        Files.write(root.resolve("main.vault"), byteArrayOf(9))
        Files.write(root.resolve("quick.bin"), byteArrayOf(6))
        // Home 0 from a start that went wrong: fillers, and a vault file of its own.
        Files.createDirectories(root.resolve("homes/0/slots/deep"))
        Files.write(root.resolve("homes/0/slots/filler-a"), byteArrayOf(1))
        Files.write(root.resolve("homes/0/slots/filler-b"), byteArrayOf(2))
        Files.write(root.resolve("homes/0/main.vault"), byteArrayOf(3))
        val h = homes()
        assertFalse(h.stuck)
        assertEquals(setOf("filler-a", "filler-b", "real", "deep"), names(root.resolve("homes/0/slots")), "the real slot is beside the fillers")
        assertContentEquals(byteArrayOf(7, 7, 7), Files.readAllBytes(root.resolve("homes/0/slots/real")))
        assertContentEquals(byteArrayOf(8), Files.readAllBytes(root.resolve("homes/0/slots/deep/more")))
        assertFalse(Files.exists(root.resolve("slots")), "the root's directory goes once it is empty")
        assertContentEquals(byteArrayOf(4), Files.readAllBytes(root.resolve("homes/0/inbox/kept")))
        assertContentEquals(byteArrayOf(6), Files.readAllBytes(root.resolve("homes/0/quick.bin")))
        // A plain file both have: the root's copy stays where it is, the home's is untouched.
        assertContentEquals(byteArrayOf(9), Files.readAllBytes(root.resolve("main.vault")))
        assertContentEquals(byteArrayOf(3), Files.readAllBytes(root.resolve("homes/0/main.vault")))
    }

    /** Storage unread: a slot file both have stays at the root, and nothing is written, added or opened until it is whole. */
    @Test fun aSlotLeftAtTheRootStopsEverythingUntilTryAgain() {
        Files.createDirectories(root.resolve("slots"))
        Files.write(root.resolve("slots/same"), byteArrayOf(7))
        Files.write(root.resolve("slots/real"), byteArrayOf(5))
        Files.createDirectories(root.resolve("homes/0/slots"))
        Files.write(root.resolve("homes/0/slots/same"), byteArrayOf(1))
        val h = homes()
        assertTrue(h.stuck)
        assertEquals(setOf("same"), names(root.resolve("slots")), "what could move did; the name both have stays at the root")
        assertContentEquals(byteArrayOf(7), Files.readAllBytes(root.resolve("slots/same")))
        assertContentEquals(byteArrayOf(1), Files.readAllBytes(root.resolve("homes/0/slots/same")))
        assertEquals(setOf("same", "real"), names(root.resolve("homes/0/slots")))
        h.front.vaults.ensureSlots()
        assertEquals(setOf("slots"), names(root.resolve("homes/0")), "no fillers, no no-vault mark, no colour file")
        assertFalse(h.front.vaults.hasNoVault())
        assertFalse(h.canAdd)
        assertNull(h.addSecond())
        assertEquals(com.vulti.engine.STORAGE_PROBLEM, kotlin.test.assertFailsWith<com.vulti.engine.ProtocolException> { h.front.vaults.locate("home") }.message)
        assertFalse(h.retryStorage(), "still unread")
        // No move failed (a name both have is not a failure): the move is marked done, and nothing moves again.
        assertTrue(Files.isRegularFile(root.resolve("homes/moved")))
        Files.delete(root.resolve("homes/0/slots/same"))
        assertFalse(h.retryStorage(), "what stayed at the root is never moved in later")
        assertFalse(Files.exists(root.resolve("homes/0/slots/same")))
        // The way out: Set aside. The root's slots are renamed, kept, never read; the start is finished.
        assertTrue(h.canSetAside)
        assertTrue(h.setAside())
        assertFalse(h.stuck)
        assertFalse(h.canSetAside)
        assertFalse(Files.exists(root.resolve("slots")))
        assertContentEquals(byteArrayOf(7), Files.readAllBytes(root.resolve("slots.aside/same")), "nothing is deleted")
        assertEquals("gold", colour(0))
        val next = homes()
        assertFalse(next.stuck)
        assertContentEquals(byteArrayOf(7), Files.readAllBytes(root.resolve("slots.aside/same")))
        assertFalse(Files.exists(root.resolve("homes/0/slots/same")), "and nothing reads it again")
        // Deleting the vault of homes/0 takes what was set aside with it.
        next.delete(next.front)
        assertFalse(Files.exists(root.resolve("slots.aside")))
        // A `slots` at the root that is not a directory is unread too, and can be set aside.
        val other = Files.createTempDirectory("vh").resolve("store")
        Files.createDirectories(other)
        Files.write(other.resolve("slots"), byteArrayOf(1))
        val o = Homes(DesktopHomes(other), key) { v -> QuickTier(v, key, 5_000) }
        assertTrue(o.stuck)
        assertContentEquals(byteArrayOf(1), Files.readAllBytes(other.resolve("slots")))
        assertTrue(o.canSetAside && o.setAside() && !o.stuck)
        assertContentEquals(byteArrayOf(1), Files.readAllBytes(other.resolve("slots.aside")))
    }

    /** A move that failed writes no mark and is run again by Try again; Set aside is not offered for it. */
    @Test fun aMoveThatFailedIsNotMarkedAndIsRunAgain() {
        Files.createDirectories(root.resolve("slots"))
        Files.write(root.resolve("slots/real"), byteArrayOf(7))
        Files.write(root.resolve("main.vault"), byteArrayOf(3))
        // What cannot be moved to another folder: a folder that is read-only, or on Windows, which has none, one with a file open in it.
        val slots = root.resolve("slots").toFile()
        val open = if (WINDOWS) java.io.RandomAccessFile(root.resolve("slots/real").toFile(), "r") else null
        if (open == null) assertTrue(slots.setWritable(false))
        val h = homes()
        val stuck = h.stuck
        val marked = Files.exists(root.resolve("homes/moved"))
        val aside = h.canSetAside || h.setAside()
        if (open != null) open.close() else slots.setWritable(true)
        assertTrue(stuck, "the move was refused")
        assertFalse(marked, "not done")
        assertFalse(aside, "nothing to set aside: the move has not run to its end")
        assertContentEquals(byteArrayOf(7), Files.readAllBytes(root.resolve("slots/real")))
        assertTrue(h.retryStorage())
        assertTrue(Files.isRegularFile(root.resolve("homes/moved")))
        assertContentEquals(byteArrayOf(7), Files.readAllBytes(root.resolve("homes/0/slots/real")))
        assertContentEquals(byteArrayOf(3), Files.readAllBytes(root.resolve("homes/0/main.vault")))
    }

    /** A removal that was cut short is finished by the next start, under its note; a note that names no home is dropped. */
    @Test fun aRemovalCutShortIsFinishedAtTheNextStart() {
        homes()
        Files.createDirectories(root.resolve("homes/1/slots"))
        Files.write(root.resolve("homes/0/main.vault"), byteArrayOf(1))
        Files.write(root.resolve("homes/1/main.vault"), byteArrayOf(2))
        for (junk in listOf("junk", "7", "")) {
            Files.writeString(root.resolve("homes/removing"), junk)
            DesktopHomes(root).moveIn()
            assertFalse(Files.exists(root.resolve("homes/removing")), "unknown content: the note is dropped")
            assertTrue(Files.isRegularFile(root.resolve("homes/0/main.vault")) && Files.isRegularFile(root.resolve("homes/1/main.vault")), "and nothing is removed")
        }
        // A number alone, as an earlier build wrote: dropped too, with nothing removed.
        for (old in listOf("0", "1")) {
            Files.writeString(root.resolve("homes/removing"), old)
            DesktopHomes(root).moveIn()
            assertFalse(Files.exists(root.resolve("homes/removing")), "a note with no id is dropped")
            assertTrue(Files.isRegularFile(root.resolve("homes/0/main.vault")) && Files.isRegularFile(root.resolve("homes/1/main.vault")), "and nothing is removed")
        }
        // The note with its id, and the folder that holds that id: the start finishes it.
        // A bare folder (a late write of a removed home could leave one) is not a home, and no start removes it.
        Files.writeString(root.resolve("homes/0/removing"), REMOVAL)
        Files.writeString(root.resolve("homes/removing"), "0 $REMOVAL")
        val h = homes()
        assertFalse(Files.exists(root.resolve("homes/removing")))
        assertEquals(listOf(1), h.all.map { it.number })
        assertEquals(1, h.front.number)
        assertFalse(Files.exists(root.resolve("homes/0")))
        Files.createDirectories(root.resolve("homes/0/inbox"))
        Files.write(root.resolve("homes/0/inbox/late"), byteArrayOf(9))
        val again = homes()
        assertEquals(listOf(1), again.all.map { it.number }, "a folder with no slots and no (+) mark is not a home")
        assertTrue(Files.isRegularFile(root.resolve("homes/0/inbox/late")))
        // (+) makes homes/0 with nothing of it.
        val plus = again.addSecond()!!
        assertEquals(0, plus.number)
        assertFalse(Files.exists(root.resolve("homes/0/inbox/late")))
        assertTrue(Files.exists(root.resolve("homes/0/new")))
    }

    /** Neither the mark nor the note can be written (as on a full disk): the vault goes all the same, and what stays is told. */
    @Test fun aRemovalThatCannotBeNotedStillRemoves() {
        val files = DesktopHomes(root)
        for (n in 0..1) Files.createDirectories(root.resolve("homes/$n/slots"))
        files.open(0).saveMain(byteArrayOf(3)); files.open(1).saveMain(byteArrayOf(2))
        // A folder with something in it where the note would go: the write fails.
        val note = root.resolve("homes/removing")
        Files.createDirectories(note.resolve("x"))
        assertTrue(files.remove(1), "nothing of it is left")
        assertFalse(Files.exists(root.resolve("homes/1")))
        assertTrue(Files.isRegularFile(root.resolve("homes/0/main.vault")), "the other vault is as it was")
        Files.delete(note.resolve("x")); Files.delete(note)
        val again = DesktopHomes(root)
        again.moveIn()
        assertTrue(again.has(0) && !again.has(1), "and it is not back after a restart")
    }

    /**
     * The move runs once. What a per-home name holds at the root after it is
     * never moved into a home, and goes with the vault of homes/0.
     */
    @Test fun afterTheMoveNothingAtTheRootIsEverMovedIntoAHome() {
        flat()
        // One name both have: the root's copy stays there (a leftover of the vault moved in).
        Files.createDirectories(root.resolve("homes/0"))
        Files.write(root.resolve("homes/0/quick.bin"), byteArrayOf(7))
        val files = DesktopHomes(root)
        files.moveIn()
        assertTrue(Files.isRegularFile(root.resolve("homes/moved")), "marked: the move has run")
        assertEquals(0L, Files.size(root.resolve("homes/moved")), "plain and empty")
        assertContentEquals(byteArrayOf(5, 5), Files.readAllBytes(root.resolve("quick.bin")), "the leftover is untouched")
        // A second vault; then the first is deleted. The second stays homes/1.
        Files.createDirectories(root.resolve("homes/1/slots"))
        files.open(1).saveMain(byteArrayOf(8, 8))
        files.open(1).saveQuick(byteArrayOf(6))
        files.remove(0)
        assertFalse(Files.exists(root.resolve("quick.bin")), "the deleted vault's leftover at the root went with it")
        assertEquals(setOf("1", "moved"), names(root.resolve("homes")))
        // Something of the old vault turns up at the root later: it is no home's.
        Files.write(root.resolve("main.vault"), byteArrayOf(3, 1, 4))
        Files.createDirectories(root.resolve("inbox"))
        Files.write(root.resolve("inbox/old-save"), byteArrayOf(2))
        Files.write(root.resolve("passkeys.json"), "[]".toByteArray())
        // The next start, through the engine's Homes.
        val h = homes()
        assertFalse(h.stuck, "no slot file among them: storage reads")
        assertEquals(listOf(1), h.all.map { it.number })
        assertFalse(Files.exists(root.resolve("homes/0")), "no homes/0 was made for them")
        assertContentEquals(byteArrayOf(8, 8), store(h.front).loadMain(), "homes/1 is the second vault, as it was")
        assertContentEquals(byteArrayOf(6), store(h.front).loadQuick())
        assertFalse(Files.exists(root.resolve("homes/1/inbox/old-save")), "nothing of the old vault went into its inbox")
        assertFalse(Files.exists(root.resolve("homes/1/passkeys.json")))
        assertContentEquals(byteArrayOf(3, 1, 4), Files.readAllBytes(root.resolve("main.vault")), "and it stays at the root, untouched")
        assertTrue(Files.isRegularFile(root.resolve("inbox/old-save")))
        // Deleting homes/1 leaves the root alone; deleting the vault of homes/0 clears it.
        DesktopHomes(root).remove(1)
        assertTrue(Files.isRegularFile(root.resolve("main.vault")))
        DesktopHomes(root).remove(0)
        assertFalse(Files.exists(root.resolve("main.vault")) || Files.exists(root.resolve("inbox")) || Files.exists(root.resolve("passkeys.json")))
    }

    /** A slot file at the root once the move is marked done: storage is unread, and it is never moved into a home. */
    @Test fun aSlotAtTheRootAfterTheMoveIsUnreadAndStaysThere() {
        flat()
        homes()
        assertTrue(Files.isRegularFile(root.resolve("homes/moved")))
        val before = names(root.resolve("homes/0/slots"))
        Files.createDirectories(root.resolve("slots"))
        Files.write(root.resolve("slots/late"), byteArrayOf(7))
        val again = homes()
        assertTrue(again.stuck, "reported: a slot file is among what is at the root")
        assertFalse(again.retryStorage())
        assertEquals(before, names(root.resolve("homes/0/slots")), "not moved into the home")
        assertContentEquals(byteArrayOf(7), Files.readAllBytes(root.resolve("slots/late")), "and untouched")
        assertTrue(again.canSetAside && again.setAside() && !again.stuck, "Set aside is the way out")
        assertContentEquals(byteArrayOf(7), Files.readAllBytes(root.resolve("slots.aside/late")))
        assertEquals(before, names(root.resolve("homes/0/slots")))
    }

    /** A new home at a start: removed only when it is empty. */
    @Test fun aNewHomeThatHoldsAVaultSurvivesAStart() {
        fun fresh(): Pair<Homes, com.vulti.engine.Home> {
            com.vulti.desktop.core.Fs.deleteTree(root)
            val h = homes(DesktopHomes(root))
            h.front.vaults.ensureSlots()
            h.front.vaults.keepVault(byteArrayOf(1, 2, 3))
            return h to assertNotNull(h.addSecond())
        }
        // Its fillers are named in the mark, one per line.
        val (_, made) = fresh()
        val fillers = names(root.resolve("homes/1/slots"))
        assertEquals(fillers, Files.readString(root.resolve("homes/1/new")).lines().toSet())
        assertEquals(fillers, store(made).slotNames().toSet())
        // The vault saved, the mark still there (cut short): kept, the mark goes, the front stays.
        made.vaults.keepVault(byteArrayOf(4, 5, 6))
        val kept = homes(DesktopHomes(root))
        assertEquals(listOf(0, 1), kept.all.map { it.number })
        assertFalse(Files.exists(root.resolve("homes/1/new")))
        assertEquals(0, kept.front.number)
        assertContentEquals(byteArrayOf(4, 5, 6), kept.home(1)!!.vaults.homeVault())
        // A slot file that is not one of its fillers, and no public bytes yet: kept.
        fresh()
        Files.write(root.resolve("homes/1/slots/share"), byteArrayOf(9))
        assertEquals(2, homes(DesktopHomes(root)).all.size)
        assertContentEquals(byteArrayOf(9), Files.readAllBytes(root.resolve("homes/1/slots/share")))
        // Only its fillers: removed.
        fresh()
        assertEquals(1, homes(DesktopHomes(root)).all.size)
        assertFalse(Files.exists(root.resolve("homes/1")))
        // No readable list in the mark: only the public bytes keep it.
        fresh()
        Files.write(root.resolve("homes/1/new"), ByteArray(0))
        Files.write(root.resolve("homes/1/slots/share"), byteArrayOf(9))
        assertEquals(1, homes(DesktopHomes(root)).all.size)
        fresh().second.vaults.keepVault(byteArrayOf(4, 5, 6))
        Files.write(root.resolve("homes/1/new"), ByteArray(0))
        assertEquals(2, homes(DesktopHomes(root)).all.size)
    }

    /**
     * A home (+) made that holds a share is never discarded (a share saved
     * by Add device may be all this computer has of a vault whose other
     * devices already count it in): on the files, then a start.
     */
    @Test fun aNewHomeThatHoldsAShareIsNeverDiscarded() {
        fun fresh(): Pair<Homes, com.vulti.engine.Home> {
            com.vulti.desktop.core.Fs.deleteTree(root)
            val h = homes(DesktopHomes(root))
            h.front.vaults.ensureSlots()
            h.front.vaults.keepVault(byteArrayOf(1, 2, 3))
            return h to assertNotNull(h.addSecond())
        }
        val share = root.resolve("homes/1/slots/share")
        // Only its fillers: Cancel removes it.
        val (none, bare) = fresh()
        assertFalse(none.newHoldsVault(bare))
        assertTrue(none.discardNew(), "nothing saved: the new home goes")
        assertFalse(Files.exists(root.resolve("homes/1")))
        assertEquals(listOf(0), none.all.map { it.number })
        // A share saved and the public bytes not written (the write failed): the run's end keeps it, in front.
        val (h, made) = fresh()
        Files.write(share, byteArrayOf(9))
        assertTrue(h.newHoldsVault(made))
        assertFalse(h.discardNew(), "a home that holds a share is not discarded")
        assertEquals(listOf(0, 1), h.all.map { it.number }.sorted())
        assertEquals(1, h.front.number)
        assertFalse(Files.exists(root.resolve("homes/1/new")), "it is a home like any other now")
        assertContentEquals(byteArrayOf(9), Files.readAllBytes(share))
        assertFalse(h.canAdd, "two vaults here")
        homes(DesktopHomes(root)).let { again ->
            assertEquals(listOf(0, 1), again.all.map { it.number }.sorted(), "and a start keeps it")
            assertEquals(1, again.front.number)
            assertContentEquals(byteArrayOf(9), Files.readAllBytes(share))
        }
        // The same when the app says a vault was saved in it (the unlock that follows writes the public bytes).
        val (k, kept) = fresh()
        Files.write(share, byteArrayOf(9))
        assertTrue(k.keepNew(kept), "kept, though its public bytes are not there yet")
        assertTrue(Files.exists(share) && !Files.exists(root.resolve("homes/1/new")))
        // Add device that saved everything and opened nothing (no vault was adopted): Done keeps it.
        val (p, whole) = fresh()
        whole.vaults.keepVault(byteArrayOf(4, 5, 6))
        Files.write(share, byteArrayOf(9))
        assertFalse(p.discardNew())
        val again = homes(DesktopHomes(root))
        assertContentEquals(byteArrayOf(4, 5, 6), again.home(1)!!.vaults.homeVault())
        assertContentEquals(byteArrayOf(9), Files.readAllBytes(share))
        assertEquals(1, again.front.number)
    }

    /**
     * The removal note names the folder by an id that is also in it: a
     * home made under the number since is never taken for the doomed one.
     */
    /** A folder whose removal was cut short (it holds the removal note's id) is no home, and a home made under its number has nothing of it. */
    @Test fun aFolderHalfRemovedIsNoHome() {
        Files.createDirectories(root.resolve("homes/0/slots"))
        Files.write(root.resolve("homes/0/slots/share"), byteArrayOf(9))
        Files.write(root.resolve("homes/0/main.vault"), byteArrayOf(2))
        Files.writeString(root.resolve("homes/0/removing"), REMOVAL)
        val note = root.resolve("homes/removing")
        val files = DesktopHomes(root)
        assertTrue(files.has(0))
        Files.writeString(note, "0 $REMOVAL")
        assertFalse(files.has(0), "the folder the removal note names, holding its id, is no home")
        Files.writeString(note, "0 ffffffffffffffffffffffffffffffff")
        assertTrue(files.has(0), "another removal's note says nothing of it")
        Files.writeString(note, "1 $REMOVAL")
        assertTrue(files.has(0), "nor one for the other number")
        Files.writeString(note, "0 $REMOVAL")
        files.made(0)
        assertFalse(Files.exists(root.resolve("homes/0/main.vault")) || Files.exists(root.resolve("homes/0/slots/share")) || Files.exists(note),
            "a home made under the number starts with nothing of what was being removed")
    }

    @Test fun aRemovalNoteNeverTakesAHomeMadeSince() {
        val first = homes()
        first.front.vaults.ensureSlots()
        first.front.vaults.keepVault(byteArrayOf(1, 2, 3))
        val note = root.resolve("homes/removing")
        // The doomed folder, cut short: it holds the note's id, and the start removes it.
        Files.createDirectories(root.resolve("homes/1/slots"))
        Files.write(root.resolve("homes/1/main.vault"), byteArrayOf(2))
        Files.writeString(root.resolve("homes/1/removing"), REMOVAL)
        Files.writeString(note, "1 $REMOVAL")
        val h = homes()
        assertFalse(Files.exists(root.resolve("homes/1")), "the folder that holds the id goes")
        assertFalse(Files.exists(note))
        assertEquals(listOf(0), h.all.map { it.number })
        // A note left for that number (its removal was never finished): (+) clears it as it makes the home.
        Files.writeString(note, "1 $REMOVAL")
        val made = assertNotNull(h.addSecond())
        assertFalse(Files.exists(note), "a home made under the number ends the removal noted for it")
        made.vaults.keepVault(byteArrayOf(4, 5, 6))
        Files.write(root.resolve("homes/1/slots/share"), byteArrayOf(9))
        assertTrue(h.keepNew(made))
        // And were a note there all the same: the folder does not hold its id, so a start removes nothing.
        Files.writeString(note, "1 $REMOVAL")
        val again = homes()
        assertEquals(listOf(0, 1), again.all.map { it.number }.sorted(), "the vault saved since is still here")
        assertContentEquals(byteArrayOf(4, 5, 6), again.home(1)!!.vaults.homeVault())
        assertContentEquals(byteArrayOf(9), Files.readAllBytes(root.resolve("homes/1/slots/share")))
        assertFalse(Files.exists(note), "the note is dropped")
        // Another removal's id in the folder is not this note's either.
        Files.writeString(root.resolve("homes/1/removing"), "ffffffffffffffffffffffffffffffff")
        Files.writeString(note, "1 $REMOVAL")
        assertEquals(2, homes().all.size)
        assertTrue(Files.exists(root.resolve("homes/1/main.vault")) && !Files.exists(note))
        Files.delete(root.resolve("homes/1/removing"))
        // Delete vault on the files: the note and the folder's id are written as agreed and gone with it.
        val last = homes()
        last.delete(last.home(1)!!)
        assertFalse(Files.exists(root.resolve("homes/1")) || Files.exists(note))
        // The only vault deleted: homes/0 is made again, and no removal of it stays noted.
        last.delete(last.home(0)!!)
        assertFalse(Files.exists(note), "the re-made homes/0 is no removal's")
        assertTrue(Files.isDirectory(root.resolve("homes/0/slots")) && !Files.exists(root.resolve("homes/0/removing")))
        assertEquals(listOf(0), homes().all.map { it.number })
        assertTrue(Files.isDirectory(root.resolve("homes/0/slots")), "and a start leaves it")
    }

    @Test fun aSecondHomeOnDiskTheReminderDeleteAndTheRename() {
        val files = DesktopHomes(root)
        val h = homes(files)
        h.front.vaults.ensureSlots()
        assertFalse(h.canAdd, "no (+) with no vault")
        val first = byteArrayOf(1, 2, 3)
        h.front.vaults.keepVault(first)
        assertTrue(h.canAdd)

        // (+): homes/1, marked new; Cancel removes it; so does a start after a run cut short.
        val tried = assertNotNull(h.addSecond())
        assertTrue(Files.exists(root.resolve("homes/1/new")) && root.resolve("homes/1/slots").isDirectory())
        assertEquals("teal", colour(1))
        assertTrue(store(tried).slotFiles().size in 5..11, "its own fillers")
        h.discardNew()
        assertFalse(Files.exists(root.resolve("homes/1")))
        assertNotNull(h.addSecond())
        assertEquals(1, homes().all.size, "a start with homes/1 still new removes it")
        assertFalse(Files.exists(root.resolve("homes/1")))

        // (+), a vault saved in it: kept, in front.
        val h2 = homes(DesktopHomes(root))
        val second = assertNotNull(h2.addSecond())
        val other = byteArrayOf(4, 5, 6)
        second.vaults.keepVault(other)
        assertTrue(h2.keepNew(second))
        assertEquals("1", Files.readString(root.resolve("front")))
        assertFalse(Files.exists(root.resolve("homes/1/new")))
        assertTrue(h2.setColour(1, "violet"))
        assertEquals(mapOf<String, Any?>("v" to 1L, "colour" to "violet"), Json.parseObject(Files.readString(root.resolve("homes/1/home.json"))))
        assertFalse(h2.setColour(0, "violet"), "the other vault's colour is refused")

        // The daily reminder counts every home; each inbox is its own.
        val s0 = store(h2.home(0)!!)
        val s1 = store(second)
        s0.addInbox(Vaults.inboxMark(first) + byteArrayOf(7))
        s1.addInbox(Vaults.inboxMark(other) + byteArrayOf(8))
        s1.addInbox(Vaults.inboxMark(other) + byteArrayOf(9))
        assertEquals(1, s0.inbox().size)
        assertEquals(2, s1.inbox().size)
        assertEquals(3, DesktopHomes.unsyncedSaves(root).size)

        // A start: two homes, home 1 in front, its colour.
        val h3 = homes(DesktopHomes(root))
        assertEquals(listOf(0, 1), h3.all.map { it.number })
        assertEquals(1, h3.front.number)
        assertEquals("violet", h3.colour(1))
        assertContentEquals(other, h3.front.vaults.homeVault())

        // Delete vault in home 0: its folder goes; homes/1 stays homes/1 (no folder is renamed), with its objects, colour, vault and inbox.
        val was1 = h3.home(1)!!
        val kept = h3.delete(h3.home(0)!!)
        assertEquals(setOf("1", "moved"), names(root.resolve("homes")))
        assertEquals("1", Files.readString(root.resolve("front")))
        assertTrue(kept === was1)
        assertEquals(1, kept.number)
        assertEquals("violet", colour(1))
        assertContentEquals(other, kept.vaults.homeVault())
        assertEquals(2, store(kept).inbox().size)
        assertEquals(2, DesktopHomes.unsyncedSaves(root).size)
        assertTrue(h3.canAdd, "(+) is back")
        // A restart: the vault is still homes/1, alone and in front; and with no `front` file too.
        val h4 = homes(DesktopHomes(root))
        assertEquals(listOf(1), h4.all.map { it.number })
        assertEquals(1, h4.front.number)
        assertEquals("violet", h4.colour(1))
        assertContentEquals(other, h4.front.vaults.homeVault())
        assertEquals(2, store(h4.front).inbox().size)
        assertFalse(Files.exists(root.resolve("homes/0")))
        Files.delete(root.resolve("front"))
        assertEquals(1, homes(DesktopHomes(root)).front.number, "no front file: the home that is there")
        Files.writeString(root.resolve("front"), "0")
        assertEquals(1, homes(DesktopHomes(root)).front.number, "a front file naming a home that is not there: the home that is")
        // (+) then makes homes/0, in a colour the vault here does not have; Cancel removes it.
        val plus = h4.addSecond()!!
        assertEquals(0, plus.number)
        assertTrue(Files.exists(root.resolve("homes/0/new")) && root.resolve("homes/0/slots").isDirectory())
        assertTrue(h4.colour(0) != "violet")
        assertEquals(1, h4.front.number)
        h4.discardNew()
        assertFalse(Files.exists(root.resolve("homes/0")))
        // Delete the only vault (it is in homes/1): one empty home 0, gold, marked no-vault.
        val empty = h3.delete(kept)
        assertEquals(0, empty.number)
        assertEquals(setOf("0", "moved"), names(root.resolve("homes")))
        assertEquals("0", Files.readString(root.resolve("front")))
        assertNull(empty.vaults.homeVault())
        assertTrue(empty.vaults.hasNoVault())
        assertEquals("gold", colour(0))
        assertTrue(DesktopHomes.unsyncedSaves(root).isEmpty())
        assertTrue(store(empty).slotFiles().size in 5..11, "fresh fillers")
    }
}

/** A home's own store, under the gate that shuts when its vault leaves this computer. */
private const val REMOVAL = "0123456789abcdef0123456789abcdef"

private fun store(h: com.vulti.engine.Home): DesktopStore = (h.files as com.vulti.engine.GatedStore).under as DesktopStore

/** Every file under [dir], by its path: its bytes. */
private fun bytesUnder(dir: java.nio.file.Path): Map<String, List<Byte>> = Files.walk(dir).use { w ->
    w.filter { Files.isRegularFile(it) }.toList().associate { dir.relativize(it).toString() to Files.readAllBytes(it).toList() }
}

/**
 * [bytesUnder] once nothing is being written there: what a vault saves on its own threads as it
 * locks or its place is left can still land after the screen has moved on, late on a busy machine.
 * A save in one home also writes every home's files again with the same bytes (DesktopStore.levelLocked).
 */
private fun settledBytesUnder(dir: java.nio.file.Path): Map<String, List<Byte>> {
    // A file gone between its listing and its read: from Files.walk that comes wrapped.
    fun read() = try { bytesUnder(dir) } catch (_: java.nio.file.NoSuchFileException) { null }
        catch (e: java.io.UncheckedIOException) { if (e.cause is java.nio.file.NoSuchFileException) null else throw e }
    var last = read()
    repeat(40) {
        Thread.sleep(500)
        val now = read()
        if (now != null && now == last) return now
        last = now
    }
    error("$dir is still being written")
}

/** The extension's fields with two vaults (BrowserBridge.kt; extension API 13). */
class BrowserHomesTest {
    /** Two vaults, "bb" in front; [fixed]: the mark the answers of one request are of. */
    private class Two(val fixed: String? = null, val log: MutableList<String> = mutableListOf(), var active: String = "bb", var open: Boolean = false) : BrowserActions {
        val mine = Credential("me", "pw")
        val found = FoundLogin("bank.com", "me", "pw")
        val card = BrowserCard("Visa", "A B", "4111111111111111", "12/30", "123")
        override fun homes(): List<BrowserHome>? = listOf(BrowserHome(1, "teal", "bb", active == "bb"), BrowserHome(0, "gold", "aa", active == "aa")).sortedBy { !it.active }
        override fun mark(): String? = fixed ?: active
        override fun fixed(): BrowserActions? = Two(active, log, active, open)
        override fun front(mark: String): String? = when {
            mark != "aa" && mark != "bb" -> "gone"
            open -> "open"
            else -> { active = mark; log += "front@$mark"; null }
        }
        override fun locked(): Boolean? = !open
        override fun query(host: String): Result<List<Credential>> = Result.success(listOf(mine))
        override fun find(query: String): Result<List<FoundLogin>> = Result.success(listOf(found))
        override fun cards(host: String): Result<List<BrowserCard>> = Result.success(listOf(card))
        override fun save(host: String, username: String, password: String): Result<Boolean> { log += "save@$fixed"; return Result.success(true) }
        override fun used(host: String, username: String, on: String?): Boolean { log += "used@$fixed"; return false }
        override fun edit(host: String, before: String, username: String, password: String, newSite: String?): Result<Boolean> { log += "edit@$fixed"; return Result.success(true) }
        override fun codeAsk(host: String, username: String): Result<String> { log += "code-ask@$fixed"; return Result.success("id") }
        override fun addCode(code: uniffi.vulti_ffi.Totp, host: String, username: String): Result<AddedCode> {
            log += "add-code@$fixed"
            return Result.success(AddedCode.Pick(listOf("me", "you")))
        }
    }

    private class One : BrowserActions {
        override fun locked(): Boolean? = true
        override fun query(host: String): Result<List<Credential>> = Result.success(listOf(Credential("me", "pw")))
        override fun save(host: String, username: String, password: String) = Result.success(true)
    }

    @Suppress("UNCHECKED_CAST")
    private fun rows(reply: JsonObject, key: String) = reply[key] as List<Map<String, Any?>>

    @Test fun rowsCarryOnlyTheirMarkAndARowRequestWithAnotherMarkIsGone() {
        val two = Two()
        val gone = mapOf<String, Any?>("ok" to false, "error" to "gone")
        val status = BrowserRequests.handle(mapOf("type" to "status"), two)
        assertEquals(listOf(mapOf("home" to 1L, "colour" to "teal", "mark" to "bb", "active" to true),
            mapOf("home" to 0L, "colour" to "gold", "mark" to "aa", "active" to false)), status["homes"], "the one in front first")
        val cred = rows(BrowserRequests.handle(mapOf("type" to "query", "host" to "bank.com"), two), "credentials").single()
        assertEquals(mapOf<String, Any?>("username" to "me", "password" to "pw", "mark" to "bb"), cred, "its mark, and nothing else about the vaults")
        val login = rows(BrowserRequests.handle(mapOf("type" to "find", "query" to "bank"), two), "logins").single()
        assertTrue(login["mark"] == "bb" && "home" !in login && "colour" !in login, "$login")
        val card = rows(BrowserRequests.handle(mapOf("type" to "cards", "host" to "shop.com"), two), "cards").single()
        assertTrue(card["mark"] == "bb" && "home" !in card && "colour" !in card && card["number"] == "4111111111111111", "$card")

        // A request about a row echoes its mark: the vault in front's, and it is done; another's, or none, and nothing is.
        for (type in listOf("used", "edit", "code-ask", "add-code")) {
            val req = mapOf("type" to type, "host" to "a.com", "username" to "u", "password" to "p", "text" to "JBSWY3DPEHPK3PXP")
            assertEquals(gone, BrowserRequests.handle(req + ("mark" to "aa"), two), "$type with the other vault's mark")
            assertEquals(gone, BrowserRequests.handle(req + ("mark" to "cc"), two), "$type with no vault's mark")
            assertEquals(gone, BrowserRequests.handle(req, two), "$type with no mark, with two vaults here")
            // A home's number in a request means nothing any more.
            assertEquals(gone, BrowserRequests.handle(req + ("home" to 1L), two), "$type naming a home")
            assertTrue(two.log.isEmpty(), "nothing done: ${two.log}")
            val done = BrowserRequests.handle(req + ("mark" to "bb"), two)
            assertTrue(done["error"] != "gone", "$type with the mark of the vault in front: $done")
            assertEquals(listOf("$type@bb"), two.log); two.log.clear()
            if (type == "add-code") assertTrue(done["error"] == "pick" && done["usernames"] == listOf("me", "you") && "logins" !in done, "$done")
        }
        // save carries no vault: the one in front when it arrives. A "home" in it is not read.
        BrowserRequests.handle(mapOf("type" to "save", "host" to "a.com", "username" to "u", "password" to "p", "home" to 0L), two)
        assertEquals(listOf("save@bb"), two.log); two.log.clear()

        // front: unknown mark "gone"; while a vault is open "open"; else that vault is in front and the answer is a fresh status.
        assertEquals(gone, BrowserRequests.handle(mapOf("type" to "front", "mark" to "cc"), two))
        assertEquals(gone, BrowserRequests.handle(mapOf("type" to "front"), two))
        two.open = true
        assertEquals(mapOf<String, Any?>("ok" to false, "error" to "open"), BrowserRequests.handle(mapOf("type" to "front", "mark" to "aa"), two))
        assertTrue(two.log.isEmpty())
        two.open = false
        val fronted = BrowserRequests.handle(mapOf("t" to "front", "mark" to "aa"), two)
        assertEquals(listOf("front@aa"), two.log); two.log.clear()
        assertEquals(listOf<Any?>(true, true, listOf(mapOf("home" to 0L, "colour" to "gold", "mark" to "aa", "active" to true),
            mapOf("home" to 1L, "colour" to "teal", "mark" to "bb", "active" to false))), listOf(fronted["ok"], fronted["locked"], fronted["homes"]))
        // Now the rows are the other vault's, and a row of the vault that was in front before is gone.
        assertEquals("aa", rows(BrowserRequests.handle(mapOf("type" to "query", "host" to "bank.com"), two), "credentials").single()["mark"])
        assertEquals(gone, BrowserRequests.handle(mapOf("type" to "used", "host" to "a.com", "username" to "u", "mark" to "bb"), two))
        assertTrue(two.log.isEmpty())
    }

    @Test fun oneVaultSendsNoneOfIt() {
        val one = One()
        assertEquals(mapOf<String, Any?>("ok" to true, "locked" to true), BrowserRequests.handle(mapOf("type" to "status"), one))
        val cred = rows(BrowserRequests.handle(mapOf("type" to "query", "host" to "bank.com"), one), "credentials").single()
        assertEquals(setOf("username", "password"), cred.keys)
        assertEquals(true, BrowserRequests.handle(mapOf("type" to "save", "host" to "a.com", "username" to "u", "password" to "p"), one)["ok"])
        // With one vault a row request needs no mark (an older extension sends none).
        assertEquals(true, BrowserRequests.handle(mapOf("type" to "used", "host" to "a.com", "username" to "u"), one)["ok"])
    }
}

/** The model with two vaults: (+), the colour, the switch, the browser (the vault in front only), delete. */
class HomesModelTest : LoopbackHarness() {
    private fun store(d: Desk) = d.dir.resolve("store")

    /** A real vault's slots still at the root, and a home 0 that holds only fillers: the share joins them and the vault opens. */
    @Test fun aVaultWhoseSlotsWereLeftAtTheRootStillOpens() {
        val (d, a, _) = newVault()
        d.add("kept.example", "me", "pw-kept")
        lockBoth(d, a)
        d.close()
        val s = store(d)
        val real = Files.list(s.resolve("homes/0/slots")).use { l -> l.map { it.fileName.toString() }.toList().toSet() }
        Files.move(s.resolve("homes/0/slots"), s.resolve("slots"))
        // (As a move cut short leaves it: not marked done. Once it is marked, nothing at the root is moved again.)
        Files.delete(s.resolve("homes/moved"))
        Files.createDirectories(s.resolve("homes/0/slots"))
        val size = Files.size(s.resolve("slots").resolve(real.first())).toInt()
        val fillers = (1..6).map { "f".repeat(8) + it }.onEach { Files.write(s.resolve("homes/0/slots/$it"), ByteArray(size) { 5 }) }.toSet()
        val again = Desk(net, "Test PC", dir = d.dir).also { desks += it }
        again.await("started with its vault") { it.hasMain && it.screen is Screen.Home }
        assertFalse(again.state.homes.unread)
        assertFalse(Files.exists(s.resolve("slots")), "nothing of the slots is left at the root")
        assertEquals(real + fillers, Files.list(s.resolve("homes/0/slots")).use { l -> l.map { it.fileName.toString() }.toList().toSet() })
        unlockHosted(again, a)
        assertTrue(again.state.entries.any { it.host == "kept.example" })
        lockBoth(again, a)
    }

    /** Storage unread on the real model: the storage screen in place of the home, nothing written, Try again, and Set aside. */
    @Test fun storageUnreadShowsItsScreenUntilSetAside() {
        val d0 = desk()
        d0.await("started") { it.screen is Screen.Home }
        d0.close()
        val s = store(d0)
        val names = Files.list(s.resolve("homes/0/slots")).use { l -> l.map { it.fileName.toString() }.toList() }
        Files.createDirectories(s.resolve("slots"))
        Files.write(s.resolve("slots").resolve(names[0]), byteArrayOf(7))
        val d = Desk(net, "Test PC", dir = d0.dir).also { desks += it }
        val unread = d.await("storage unread") { it.homes.unread && it.screen is Screen.Home }
        assertFalse(unread.homes.canAdd)
        assertEquals(names.toSet(), Files.list(s.resolve("homes/0/slots")).use { l -> l.map { it.fileName.toString() }.toList().toSet() })
        d.model.retryStorage()
        Thread.sleep(300)
        assertTrue(d.state.homes.unread, "still unread")
        // The move has run to its end: what it left is never moved in, and "Set aside and continue" is offered.
        assertTrue(Files.isRegularFile(s.resolve("homes/moved")))
        val kept = Files.readAllBytes(s.resolve("homes/0/slots").resolve(names[0]))
        d.await("Set aside is offered") { it.homes.unread && it.homes.canSetAside }
        d.model.setStorageAside()
        val whole = d.await("whole again") { !it.homes.unread }
        assertFalse(whole.homes.canSetAside)
        assertFalse(Files.exists(s.resolve("slots")))
        assertContentEquals(byteArrayOf(7), Files.readAllBytes(s.resolve("slots.aside").resolve(names[0])), "kept, not deleted")
        assertContentEquals(kept, Files.readAllBytes(s.resolve("homes/0/slots").resolve(names[0])), "the vault's own slot is as it was")
        assertEquals(names.toSet(), Files.list(s.resolve("homes/0/slots")).use { l -> l.map { it.fileName.toString() }.toList().toSet() })
    }

    /**
     * A member's ask for a code is answered by the vault it was asked of and
     * no other, through the real Send code (DesktopModel.sendAskCode): the
     * same site and username are in both vaults with different secrets, and
     * each code is checked against the secret that vault itself keeps. Then
     * that vault is deleted while the member's session with it is running:
     * nothing made for the homes that went writes into the folder that is
     * home 0 afterwards (the real file-backed homes).
     */
    @Test fun aMembersAskIsAnsweredByItsOwnVaultAndADeleteWithASessionRunningWritesNothingLate() {
        val (d, a, _) = newVault()
        d.model.saveEntry(null, "bank.example", "sam", "pw-A", "", true, uniffi.vulti_ffi.totpFromSecret("JBSWY3DPEHPK3PXP", "Bank", "sam"))
        val inA = d.await("saved in the first vault") { login(it.entries, "bank.example") != null }.let { login(it.entries, "bank.example")!! }
        // What the first vault itself keeps for the login: its codes are worked out from this.
        val keptA = inA.totp!!
        d.model.setShared(inA.id, true)
        d.await("shared") { inA.id in it.sharedIds }
        val agent = com.vulti.desktop.agent.RemoteAgent(Files.createTempDirectory("va"), "Member bot",
            com.vulti.desktop.agent.AgentNet(net.finder, net::advertiser, net.syncAdvertiser(), net.syncBrowser(), fast))
        try {
            val mcp = com.vulti.desktop.agent.AgentMcp(agent)
            var nextId = 1
            @Suppress("UNCHECKED_CAST")
            fun call(tool: String, args: Map<String, Any?> = emptyMap()): String {
                val reply = Json.parseObject(mcp.handleLine(Json.write(mapOf("jsonrpc" to "2.0", "id" to nextId++, "method" to "tools/call",
                    "params" to mapOf("name" to tool, "arguments" to args))))!!)
                return ((reply["result"] as JsonObject)["content"] as List<JsonObject>).single()["text"] as String
            }
            d.model.openSettings()
            d.screen<Screen.Settings>("settings")
            d.model.showShareCode()
            val code = d.screen<Screen.ShowCode>("share code") { it.title == "Scan with their device" }.qr
            val joined = java.util.concurrent.LinkedBlockingQueue<com.vulti.engine.Outcome>()
            kotlin.concurrent.thread(isDaemon = true) { joined.put(agent.join(code)) }
            d.screen<Screen.ShareAsk>("asked")
            d.model.answerShare(true)
            assertTrue(joined.next() is com.vulti.engine.Outcome.SharedBy)
            d.screen<Screen.Sharing>("shared with") { it.end == true }
            Thread.sleep(300)
            d.model.done()
            agent.startSync()
            assertTrue(eventually { "bank.example" in call("vulti_get", mapOf("site" to "bank.example")) }, "the member has the first vault's login")

            // A second vault, with the same site and username and another secret; it is open and in front.
            lockBoth(d, a)
            d.await("(+) is offered") { it.homes.canAdd }
            d.model.addAnotherVault(false)
            d.await("the picker") { it.homes.picking }
            d.model.colourPicked()
            d.screen<Screen.VaultName>("the new vault's name")
            val c = phone("Phone C"); val e = phone("Phone D")
            setup(d, c, e, "second")
            d.await("two vaults, the second in front") { it.homes.two && it.homes.front == 1 }
            d.model.saveEntry(null, "bank.example", "sam", "pw-B", "", true, uniffi.vulti_ffi.totpFromSecret("KRSXG5CTMVRXEZLUKRSXG5CT", "Bank", "sam"))
            val keptB = d.await("saved in the second vault") { login(it.entries, "bank.example") != null }.let { login(it.entries, "bank.example")!!.totp!! }
            assertTrue(keptA.secret != keptB.secret, "the two vaults keep different secrets for the same login")
            fun codes(t: uniffi.vulti_ffi.Totp): List<String> {
                val now = System.currentTimeMillis() / 1000
                return listOf(now - 30, now, now + 30).map { uniffi.vulti_ffi.totpCode(t, it.toULong()).code }
            }
            fun given(reply: String, t: uniffi.vulti_ffi.Totp) = codes(t).any { "\"code\":\"$it\"" in reply }

            // The member asks while the second vault is open: the ask is the first vault's, and the open vault never answers it.
            val first = java.util.concurrent.LinkedBlockingQueue<String>()
            kotlin.concurrent.thread(isDaemon = true) { first.put(call("vulti_need_code", mapOf("site" to "bank.example"))) }
            val asked = d.await("the owner is asked") { it.memberAsk != null }.memberAsk!!
            assertEquals(0, asked.ask.home, "the ask is held by the first vault's home")
            assertEquals(1, d.state.homes.front)
            d.model.sendAskCode()
            val after = d.await("answered, or it says why not") { it.memberAsk == null || it.memberAsk?.status != null }
            if (after.memberAsk != null) {
                // Locked, this computer has only its piece of the first vault's code: no code from here, and it says so.
                assertTrue(after.memberAsk!!.status in setOf("Approve on your other device too.",
                    "No other device of yours is reachable. Open Vulti on one, then try again.", "No code here for this login."), "${after.memberAsk!!.status}")
                d.model.declineAsk()
            }
            val reply1 = first.poll(30, java.util.concurrent.TimeUnit.SECONDS) ?: error("no answer")
            assertFalse(given(reply1, keptB), "never the open second vault's code: $reply1")
            assertTrue(given(reply1, keptA) || "declined" in reply1, "the first vault's code, or none: $reply1")
            d.await("the ask is closed") { it.memberAsk == null }

            // The first vault open and in front: its own code goes to the member.
            lockBoth(d, c)
            unlockScanned(d, a)
            assertEquals(0, d.state.homes.front)
            val second = java.util.concurrent.LinkedBlockingQueue<String>()
            kotlin.concurrent.thread(isDaemon = true) { second.put(call("vulti_need_code", mapOf("site" to "bank.example"))) }
            d.await("asked again") { it.memberAsk != null && it.memberAsk?.status == null }
            d.model.sendAskCode()
            d.await("sent and closed") { it.memberAsk == null }
            val reply2 = second.poll(30, java.util.concurrent.TimeUnit.SECONDS) ?: error("no answer")
            assertTrue(given(reply2, keptA) && !given(reply2, keptB), "the first vault's code, from the secret it keeps: $reply2")

            // Delete the first vault while the member's session with it is running and saves are on their way.
            val home0 = store(d).resolve("homes/0"); val home1 = store(d).resolve("homes/1")
            val old0 = d.model.homes.home(0)!!; val old1 = d.model.homes.home(1)!!
            val secondMain = Files.readAllBytes(home1.resolve("main.vault"))
            val secondInbox = DesktopStore.unsyncedSaves(home1).size
            val sending = java.util.concurrent.atomic.AtomicBoolean(true)
            val sender = kotlin.concurrent.thread(isDaemon = true) {
                var n = 0
                while (sending.get()) { try { call("vulti_add", mapOf("site" to "inflight-${n++}.example", "username" to "m", "password" to "pw-m")) } catch (_: Exception) {}; Thread.sleep(40) }
            }
            Thread.sleep(300)
            d.model.deleteVault("DELETE")
            d.await("one vault again") { !it.unlocked && it.screen is Screen.Home && !it.homes.two }
            // No folder is renamed: the second vault is still home 1, with the objects it had.
            assertTrue(d.model.homes.all.size == 1 && d.model.homes.front === old1 && old1.number == 1, "the second vault stays home 1")
            assertEquals(1, d.state.homes.front)
            // Whatever is still running for the home that went, and every writer it had, lands nowhere.
            old0.files.addInbox(byteArrayOf(1, 2, 3))
            old0.files.saveMain(byteArrayOf(8)); old0.files.saveQuick(byteArrayOf(7)); old0.files.saveActivity(byteArrayOf(7))
            d.platform.deviceKey.authorize(5_000)
            old0.quick.approved()
            try { old0.quick.saveLocked("late.example", "l", "late-A") } catch (_: Exception) {}
            Thread.sleep(1_500)
            sending.set(false); sender.join(5_000)
            assertFalse(Files.exists(home0), "the folder of the home that went does not come back")
            assertContentEquals(secondMain, Files.readAllBytes(home1.resolve("main.vault")), "home 1 is the second vault, as it was")
            assertEquals(secondInbox, DesktopStore.unsyncedSaves(home1).size, "nothing was put in its inbox: not a late write, not the member's saves for the vault that went")
            assertTrue(agent.unsynced() > 0, "the member's saves were for the vault that went: nobody took them")
            assertTrue((old0.files as com.vulti.engine.GatedStore).gate.isShut && !(old1.files as com.vulti.engine.GatedStore).gate.isShut,
                "what was made for the home that went is shut; the vault that stayed is not")
            assertEquals("1", Files.readString(store(d).resolve("front")))
            unlockHosted(d, c, "second")
            val now = d.state
            assertTrue(login(now.entries, "bank.example")?.password == "pw-B" && now.entries.none { it.host.startsWith("inflight-") || it.host == "late.example" } &&
                now.pending.none { it.host.startsWith("inflight-") || it.host == "late.example" },
                "the second vault opens with its own login and nothing of the first vault, its member or a late write")
        } finally { agent.close() }
    }

    @Suppress("UNCHECKED_CAST")
    private fun rows(reply: JsonObject, key: String) = reply[key] as List<Map<String, Any?>>

    /**
     * (+) and a scanned Add device code: this computer joins another vault
     * as its new device. [seam] is what happens once it said `saved`.
     * Returns the phone that hosted.
     */
    private fun joinSecond(d: Desk, seam: (Vaults) -> Boolean): Phone {
        val h = secondHost()
        d.model.addAnotherVault(true)
        d.await("the picker") { it.homes.picking }
        d.model.colourPicked()
        d.screen<Screen.Scan>("the scanner")
        com.vulti.engine.JoinSeam.saved = { v -> if (v.home == 1) seam(v) else false }
        try {
            d.model.scanned(h.code)
            d.screen<Screen.Result>("the run ended, nothing open here")
        } finally { com.vulti.engine.JoinSeam.saved = null }
        assertTrue(h.host.next().let { it is Outcome.AddedDevice && lockOpened(it) }, "the host counts this computer in")
        lockOpened(h.survivor.next())
        return h.x
    }

    private class SecondHost(val x: Phone, val host: java.util.concurrent.LinkedBlockingQueue<Outcome>,
                             val survivor: java.util.concurrent.LinkedBlockingQueue<Outcome>, val code: String)

    /** Another vault ("second", with second.example in it) whose phone X hosts Add device: the code this computer scans. */
    private fun secondHost(): SecondHost {
        val other = desk("Other PC")
        val x = phone("Phone X"); val y = phone("Phone Y")
        setup(other, x, y, "second")
        other.add("second.example", "two", "pw-2")
        // Phone X takes the login in, so it has it to give after the other computer is gone.
        other.lock()
        unlockHosted(other, x, "second")
        assertTrue(eventually { x.entries().any { it.host == "second.example" } })
        lockBoth(other, x)
        other.close()
        val host = x.addDevice("second")
        val (_, q1) = x.addQrs.next()
        val survivor = y.scan(q1)
        val (_, q2) = x.addQrs.next()
        return SecondHost(x, host, survivor, q2)
    }

    /**
     * Done pressed while an Add device run of (+) is about to save its
     * share: the new home is never removed under the run. It is settled
     * when the run has ended, and the first vault is as it was.
     */
    @Test fun aRunLeftForTheHomeScreenKeepsItsHomeUntilItHasEnded() {
        val (d, a, _) = newVault()
        d.add("first.example", "one", "pw-1")
        lockBoth(d, a)
        val h = secondHost()
        d.model.addAnotherVault(true)
        d.await("the picker") { it.homes.picking }
        d.model.colourPicked()
        d.screen<Screen.Scan>("the scanner")
        val there = java.util.concurrent.atomic.AtomicReference<Boolean?>()
        com.vulti.engine.JoinSeam.writing = { v ->
            if (v.home == 1) {
                d.model.done()
                d.screen<Screen.Home>("left for the home screen")
                Thread.sleep(500)
                there.set(Files.isDirectory(store(d).resolve("homes/1/slots")))
            }
        }
        try {
            d.model.scanned(h.code)
            assertTrue(eventually(60_000) { there.get() != null }, "the run came to its save")
        } finally { com.vulti.engine.JoinSeam.writing = null }
        assertEquals(true, there.get(), "the new home is still there under the run that saves into it")
        // The run has ended: its home is kept if it saved a share, and gone if it did not. Never half of one.
        val after = d.await("settled", 60_000) { it.screen is Screen.Home && (it.homes.two || it.homes.canAdd) }
        if (after.homes.two) assertTrue(Files.list(store(d).resolve("homes/1/slots")).use { it.count() } > 0 && !Files.exists(store(d).resolve("homes/1/new")))
        else assertTrue(eventually { !Files.exists(store(d).resolve("homes/1")) }, "nothing of the new home stays")
        if (after.homes.two) {
            // The home screen shows a moment before the run lets go of its vault; a click on the other logo does nothing until then.
            val atRest = DesktopModel::class.java.getDeclaredMethod("atRest").also { it.isAccessible = true }
            assertTrue(eventually(20_000) { atRest.invoke(d.model) == true }, "the run lets go of its vault")
            d.model.switchHome()
            d.await("the first vault in front") { it.homes.front == 0 }
        }
        unlockHosted(d, a)
        assertTrue(d.state.entries.any { it.host == "first.example" }, "the first vault is as it was")
        lockBoth(d, a)
    }

    /** Add device by (+) that fails before it said `saved`: nobody counted this computer in, so what it wrote goes and no second vault stays. */
    @Test fun addDeviceThatFailsBeforeSavedLeavesNoVault() {
        val (d, a, _) = newVault()
        d.add("first.example", "one", "pw-1")
        lockBoth(d, a)
        val h = secondHost()
        d.model.addAnotherVault(true)
        d.await("the picker") { it.homes.picking }
        d.model.colourPicked()
        d.screen<Screen.Scan>("the scanner")
        val wrote = java.util.concurrent.atomic.AtomicInteger(-1)
        com.vulti.engine.JoinSeam.saving = { v ->
            if (v.home == 1) {
                wrote.set(if (Files.isRegularFile(store(d).resolve("homes/1/main.vault"))) 1 else 0)
                throw java.io.IOException("gone")
            }
        }
        try {
            d.model.scanned(h.code)
            d.screen<Screen.Result>("failed") { !it.ok }
        } finally { com.vulti.engine.JoinSeam.saving = null }
        assertEquals(1, wrote.get(), "it had saved the vault when it failed")
        d.model.done()
        d.screen<Screen.Home>("the locked home")
        val one = d.await("one vault, and (+) again") { !it.homes.two && it.homes.canAdd && it.homes.front == 0 }
        assertFalse(one.homes.unopened)
        assertTrue(eventually { !Files.exists(store(d).resolve("homes/1")) }, "nothing of the vault it could not join stays")
        unlockHosted(d, a)
        assertTrue(d.state.entries.any { it.host == "first.example" }, "the first vault is as it was")
        lockBoth(d, a)
    }

    /**
     * A vault that Add device saved here and that was never opened here:
     * its locked home, and no other, offers "Remove this vault", which
     * removes that vault only.
     */
    @Test fun aVaultNeverOpenedHereCanBeRemoved() {
        val (d, a, _) = newVault()
        d.add("first.example", "one", "pw-1")
        lockBoth(d, a)
        assertFalse(d.state.homes.unopened, "never for a vault made or opened here")
        d.model.removeUnopened()
        Thread.sleep(500)
        assertTrue(Files.isRegularFile(store(d).resolve("homes/0/main.vault")), "and asked for all the same, nothing is removed")
        joinSecond(d) { true }
        d.model.done()
        d.screen<Screen.Home>("the locked home")
        d.await("the vault never opened here offers Remove this vault") { it.homes.two && it.homes.front == 1 && it.homes.unopened }
        assertTrue(Files.isRegularFile(store(d).resolve("homes/1/unopened")))
        assertEquals(0L, Files.size(store(d).resolve("homes/1/unopened")))
        assertFalse(Files.exists(store(d).resolve("homes/0/unopened")))
        // The first vault in front: not offered, and not done.
        d.model.switchHome()
        d.await("the first vault in front") { it.homes.front == 0 }
        Thread.sleep(500)
        assertFalse(d.state.homes.unopened, "the vault opened here never offers it")
        val first = settledBytesUnder(store(d).resolve("homes/0"))
        d.model.removeUnopened()
        Thread.sleep(500)
        assertTrue(d.state.homes.two && Files.isRegularFile(store(d).resolve("homes/0/main.vault")))
        d.model.switchHome()
        d.await("back") { it.homes.front == 1 && it.homes.unopened }
        d.model.removeUnopened()
        val one = d.await("that vault is gone, the other in front") { !it.homes.two && it.homes.front == 0 && it.screen is Screen.Home && it.hasMain }
        assertFalse(one.homes.unopened)
        assertTrue(eventually { !Files.exists(store(d).resolve("homes/1")) && !Files.exists(store(d).resolve("homes/removing")) })
        assertEquals(first.keys, settledBytesUnder(store(d).resolve("homes/0")).keys, "no file of the other vault went")
        unlockHosted(d, a)
        assertTrue(d.state.entries.any { it.host == "first.example" }, "the first vault is as it was")
        lockBoth(d, a)
    }

    /**
     * While (+) is in progress: the browser is still answered by the first
     * vault, a camera ask waits, and (+) asked during a user check says
     * why not.
     */
    @Test fun whileAVaultIsBeingAddedTheFirstOneStillAnswers() {
        val (d, a, b) = newVault()
        d.add("first.example", "one", "pw-1")
        lockBoth(d, a); b.lock()
        d.await("(+) is offered") { it.homes.canAdd }
        // (+) during a user check: refused, and it says so.
        d.platform.userCheck.answer = { d.model.addAnotherVault(false); Thread.sleep(500); true }
        try { assertEquals(listOf("one"), d.model.browserActions.query("first.example").getOrThrow().map { it.username }) }
        finally { d.platform.userCheck.answer = { true } }
        d.screen<Screen.Home>("(+) refused says so") { it.note == com.vulti.engine.ADD_BUSY }
        assertFalse(d.state.homes.picking || Files.exists(store(d).resolve("homes/1")), "and nothing was made")
        // (+): the picker is up, the new home is empty. The browser's row request is still the first vault's.
        d.model.addAnotherVault(false)
        d.await("the picker") { it.homes.picking }
        assertEquals(listOf("one"), d.model.browserActions.query("first.example").getOrThrow().map { it.username },
            "the browser is answered by the vault this computer has")
        assertTrue(d.state.homes.picking && Files.exists(store(d).resolve("homes/1/new")), "(+) goes on")
        // A camera ask from the first vault's phone waits: the scanner never opens in the new, empty home.
        a.auto.start()
        val ask = a.auto.scanAsk("unlock", a.name)
        Thread.sleep(6_000)
        assertTrue(d.state.screen is Screen.Home && d.state.homes.picking, "the ask waits under the picker: ${d.state.screen}")
        d.model.colourPicked()
        d.screen<Screen.VaultName>("the new vault's name")
        Thread.sleep(2_000)
        assertTrue(d.state.screen is Screen.VaultName, "and under the setup")
        d.model.done()
        d.screen<Screen.Scan>("(+) is over: the camera opens for the ask", 30_000)
        assertFalse(Files.exists(store(d).resolve("homes/1")), "in the first vault, the new home gone")
        a.auto.scanAskEnd(ask)
        d.screen<Screen.Home>("its end closes the camera", 30_000)
        a.auto.stop()
    }

    /**
     * Show code for the first vault's login while (+) is in progress: the
     * first vault's own code. And a check that the vault being added went
     * away under (its (+) was left) does nothing in a home that is gone.
     */
    @Test fun showCodeWhileAVaultIsBeingAdded() {
        val (d, a, b) = newVault()
        val whole = uniffi.vulti_ffi.totpFromSecret("JBSWY3DPEHPK3PXP", "Site", "old")
        d.lock()
        unlockHosted(d, a)
        // (The phone's own package holds its piece of each code: built from its open vault, as its app does.)
        val open = a.vault!!
        open.listeners.add(object : com.vulti.engine.VaultSession.Listener {
            override fun onContents(contents: uniffi.vulti_ffi.VaultContents) { a.approve(); a.quick.noteEntries(open.vaultBytes, contents.entries, open); a.quick.rebuildIfApproved() }
        })
        d.model.saveEntry(null, "site.com", "old", "p0", "", true, whole)
        d.screen<Screen.Detail>("saved")
        assertTrue(eventually { a.entries().any { it.host == "site.com" && it.totp != null } }, "the phone has the login")
        assertTrue(eventually { a.approve(); a.quick.lookup("site.com").any { it.totp != null } }, "and its piece of the code")
        lockBoth(d, a); b.lock()
        a.get("site.com")
        a.approve()
        val seen = a.quick.lookup("site.com")
        val piece = assertNotNull(seen.firstOrNull { it.username == "old" }?.totp, "the phone's piece of the code: ${seen.map { it.username to (it.totp != null) }} ${a.get("site.com").size}")
        assertTrue(piece.piece.toInt() != 0)
        a.auto.start()
        fun asked() {
            // Once: with no session open yet the phone keeps it, and sends it on the first one.
            a.approve(); a.auto.sendCodePiece("site.com", "old", piece)
            d.await("the code is asked for here", 60_000) { it.codeAsk != null && it.codeAsk?.code == null }
        }
        fun right(t: uniffi.vulti_ffi.Totp?): Boolean {
            val now = System.currentTimeMillis() / 1000
            return t != null && listOf(now - 30, now, now + 30).any { uniffi.vulti_ffi.totpCode(t, it.toULong()).code == uniffi.vulti_ffi.totpCode(whole, it.toULong()).code }
        }
        asked()
        d.model.addAnotherVault(false)
        d.await("the picker") { it.homes.picking }
        // The same piece again while the check is up (a second Get on the phone): what was approved still shows.
        var again = false
        d.platform.userCheck.answer = {
            again = a.auto.sendCodePiece("site.com", "old", piece)
            Thread.sleep(2_000); true
        }
        d.model.showCode()
        val shown = d.await("answered") { it.codeAsk?.code != null || it.codeAsk?.failed == true }
        d.platform.userCheck.answer = { true }
        assertTrue(again, "it was sent again, over an open session")
        assertTrue(right(shown.codeAsk?.code), "the first vault's code, with a vault being added: failed=${shown.codeAsk?.failed}")
        d.model.dismissCode()
        d.await("closed") { it.codeAsk == null }
        // The vault being added goes away under the check: what was asked is not done.
        Thread.sleep(1_000)
        asked()
        d.platform.userCheck.answer = {
            d.model.colourPicked()
            d.screen<Screen.VaultName>("the new vault's name")
            d.model.done()
            eventually { !Files.exists(store(d).resolve("homes/1")) } && run { Thread.sleep(300); true }
        }
        try {
            d.model.showCode()
            Thread.sleep(3_000)
        } finally { d.platform.userCheck.answer = { true } }
        assertFalse(Files.exists(store(d).resolve("homes/1")))
        assertNull(d.state.codeAsk?.code, "the home it was asked in went during the check: nothing is done")
        // Asked again, with nothing in the way: shown.
        d.model.showCode()
        val last = d.await("answered") { it.codeAsk?.code != null || it.codeAsk?.failed == true }
        assertTrue(right(last.codeAsk?.code), "failed=${last.codeAsk?.failed}")
        d.model.dismissCode()
        d.await("closed") { it.codeAsk == null }
        // Another login's piece while the check is up: its ask shows, and the code approved for the first never does.
        asked()
        d.platform.userCheck.answer = { a.auto.sendCodePiece("site.com", "other", piece); Thread.sleep(2_000); true }
        try {
            d.model.showCode()
            d.await("the other login's ask") { it.codeAsk?.username == "other" }
            Thread.sleep(3_000)
        } finally { d.platform.userCheck.answer = { true } }
        assertEquals("other", d.state.codeAsk?.username)
        assertTrue(d.state.codeAsk?.code == null && d.state.codeAsk?.failed != true, "nothing is shown for a login that was not approved")
        d.model.dismissCode()
        a.auto.stop()
    }

    /**
     * Add vault on this computer whose first device cannot be told `done`:
     * no device saved the vault, so what this computer wrote goes again and
     * it has no vault, as before. The setup then works.
     */
    @Test fun aSetupThatCannotTellItsFirstDeviceLeavesNoVault() {
        val d = desk()
        val a = phone("Phone A"); val b = phone("Phone B")
        val saved = java.util.concurrent.atomic.AtomicInteger(-1)
        com.vulti.engine.JoinSeam.telling = {
            saved.set(if (Files.isRegularFile(store(d).resolve("homes/0/main.vault"))) 1 else 0)
            throw java.io.IOException("gone")
        }
        try {
            d.model.startUnlock()
            d.screen<Screen.VaultName>("vault name")
            d.model.unlock("home")
            d.screen<Screen.NoVault>("no vault")
            d.model.createVault("home", twoDevices = false)
            a.scan(d.screen<Screen.ShowCode>("phone 1 code") { it.title == "Scan with your second device" }.qr)
            b.scan(d.screen<Screen.ShowCode>("phone 2 code") { it.title == "Scan with your third device" }.qr)
            d.screen<Screen.Result>("failed", 60_000) { !it.ok }
        } finally { com.vulti.engine.JoinSeam.telling = null }
        assertEquals(1, saved.get(), "it had saved the vault when it failed")
        assertFalse(Files.exists(store(d).resolve("homes/0/main.vault")), "a vault no other device holds does not stay")
        d.model.done()
        d.await("no vault here") { it.screen is Screen.Home && !it.hasMain }
        setup(d, phone("Phone C"), phone("Phone D"))
        assertTrue(Files.isRegularFile(store(d).resolve("homes/0/main.vault")))
    }

    /** (+) while what is left of a deleted vault cannot be removed: no vault is made over it, and it says so. */
    @Test fun addRefusedOverLeftoversSaysSo() {
        val (d, a, _) = newVault()
        lockBoth(d, a)
        d.await("(+) is offered") { it.homes.canAdd }
        // A removal cut short, whose folder cannot be removed now either.
        val left = store(d).resolve("homes/1")
        Files.createDirectories(left.resolve("slots/kept"))
        Files.write(left.resolve("slots/kept/file"), byteArrayOf(1))
        Files.writeString(left.resolve("removing"), "00112233445566778899aabbccddeeff")
        Files.writeString(store(d).resolve("homes/removing"), "1 00112233445566778899aabbccddeeff")
        // Windows has no read-only folder, but refuses to delete a file that is open; elsewhere it is the other way round.
        val locked = left.resolve("slots/kept").toFile()
        val open = if (WINDOWS) java.io.RandomAccessFile(left.resolve("slots/kept/file").toFile(), "r") else null
        if (open == null) assertTrue(locked.setWritable(false))
        try {
            d.model.addAnotherVault(false)
            d.screen<Screen.Home>("(+) refused says so") { it.note == com.vulti.engine.ADD_NOT_CLEARED }
            assertFalse(d.state.homes.picking || d.state.homes.two)
            assertTrue(Files.exists(left.resolve("slots/kept/file")) && !Files.exists(left.resolve("new")), "nothing was made over what is left")
        } finally { if (open != null) open.close() else locked.setWritable(true) }
        // It can be removed now: (+) makes the new home, with nothing of the old in it.
        d.model.addAnotherVault(false)
        d.await("the picker") { it.homes.picking }
        assertFalse(Files.exists(left.resolve("slots/kept")) || Files.exists(left.resolve("removing")) || Files.exists(store(d).resolve("homes/removing")))
        d.model.colourPicked()
        d.screen<Screen.VaultName>("the new vault's name")
        d.model.done()
        d.screen<Screen.Home>("back")
    }

    /** After [joinSecond] and Done: the vault it saved is this computer's second vault, in front, and opens after a restart. */
    private fun keptAndOpens(d: Desk, x: Phone) {
        assertFalse(d.state.unlocked)
        d.model.done()
        val home = d.screen<Screen.Home>("the locked home")
        assertNull(home.note, "its save was finished: nothing to say")
        val two = d.await("two vaults, the new one in front") { it.homes.two && it.homes.front == 1 && it.hasMain }
        assertFalse(two.homes.canAdd)
        assertTrue(Files.isDirectory(store(d).resolve("homes/1/slots")) && !Files.exists(store(d).resolve("homes/1/new")),
            "the home that holds the saved share stays")
        assertTrue(Files.isRegularFile(store(d).resolve("homes/1/main.vault")))
        // Never opened here: marked so, and its locked home offers "Remove this vault" until it is.
        assertTrue(Files.isRegularFile(store(d).resolve("homes/1/unopened")), "a (+) join marks the vault it saved as never opened here")
        d.await("Remove this vault is offered") { it.homes.unopened }
        Thread.sleep(300)
        assertTrue(Files.isDirectory(store(d).resolve("homes/1/slots")), "and nothing removes it after")
        d.close()
        val d2 = Desk(net, d.name, dir = d.dir).also { desks += it }
        val again = d2.await("started again") { it.screen is Screen.Home && it.hasMain }
        assertTrue(again.homes.two && again.homes.front == 1, "a restart: both vaults, the new one in front")
        d2.await("still offered after a restart") { it.homes.unopened }
        // A name that is not the vault's opens the decoy. Were the button still there after it, it would say so.
        unlockHosted(d2, x, "not the name")
        assertFalse(Files.exists(d.dir.resolve("store/homes/1/unopened")), "opened here, by its decoy: the mark goes")
        lockBoth(d2, x)
        Thread.sleep(500)
        assertFalse(d2.state.homes.unopened, "and Remove this vault does not tell that it was the decoy")
        unlockHosted(d2, x, "second")
        assertFalse(d2.state.homes.unopened)
        assertTrue(d2.state.entries.any { it.host == "second.example" } && d2.state.entries.none { it.host == "first.example" },
            "the share saved here opens the vault it joined")
        lockBoth(d2, x)
        Thread.sleep(500)
        assertFalse(d2.state.homes.unopened, "and Remove this vault is not offered again")
    }

    /** Add device by (+) whose host sent no partial: "Device added", nothing opened; Done must not remove the share it saved. */
    @Test fun addDeviceThatOpensNothingKeepsTheVaultItSaved() {
        val (d, _, _) = newVault()
        d.add("first.example", "one", "pw-1")
        d.lock()
        val x = joinSecond(d) { true }
        d.screen<Screen.Result>("Device added") { it.ok && it.title == "Device added" }
        keptAndOpens(d, x)
    }

    /** The same when the run fails after `saved` (the connection went before `done`). */
    @Test fun addDeviceThatFailsAfterSavedKeepsTheVaultItSaved() {
        val (d, _, _) = newVault()
        d.add("first.example", "one", "pw-1")
        d.lock()
        val x = joinSecond(d) { throw java.io.IOException("gone") }
        d.screen<Screen.Result>("failed") { !it.ok }
        keptAndOpens(d, x)
    }

    @Test fun aSecondVaultItsColourTheSwitchTheBrowserAndDelete() {
        val (d, a, _) = newVault()
        d.add("first.example", "one", "pw-1")
        // The same site and username in both vaults, with another password in each.
        d.add("bank.example", "sam", "pw-A")
        d.lock()
        val alone = d.await("(+) is offered") { it.homes.canAdd }
        assertTrue(!alone.homes.two && alone.homes.colour == "gold" && alone.homes.other == null)
        assertNull(BrowserRequests.handle(mapOf("type" to "status"), d.model.browserActions)["homes"], "one vault: no homes")

        // (+): the colour picker first, over the locked home; the new home is not removed while it is up.
        d.model.addAnotherVault(false)
        val first = d.await("the picker opens at once") { it.homes.picking }
        assertTrue(first.screen is Screen.Home && !first.homes.two)
        assertEquals(listOf<Any?>("teal", "gold"), listOf(first.homes.colour, first.homes.inUse), "the new vault's colour shows; the first vault's is in use")
        assertTrue(Files.exists(store(d).resolve("homes/1/new")))
        d.model.setColour("gold")
        d.model.setColour("blue")
        d.await("picked for the new vault") { it.homes.colour == "blue" }
        assertEquals("gold", HomeColour.stored(Files.readAllBytes(store(d).resolve("homes/0/home.json"))), "the first vault keeps its own")
        assertTrue(Files.exists(store(d).resolve("homes/1")), "nothing removed the new home under the picker")
        // Done: on to the setup, in that colour. Cancel there: nothing of the second home stays.
        d.model.colourPicked()
        d.screen<Screen.VaultName>("the new vault's name")
        assertTrue(!d.state.homes.picking && d.state.homes.colour == "blue")
        assertFalse(d.state.homes.two, "not a second vault until one is saved")
        d.model.done()
        d.screen<Screen.Home>("back on the home")
        assertTrue(eventually { !Files.exists(store(d).resolve("homes/1")) }, "the new home is removed")
        d.await("(+) again, and the first vault's home, in its colour") { it.homes.canAdd && it.hasMain && it.homes.colour == "gold" }

        // (+), Add vault: its colour first, then the setup; saved, it comes to the front. No picker after the save.
        d.model.addAnotherVault(false)
        d.await("the picker") { it.homes.picking }
        d.model.setColour("gold")
        d.model.setColour("violet")
        d.await("its colour shows at once") { it.homes.colour == "violet" }
        d.model.colourPicked()
        d.screen<Screen.VaultName>("the new vault's name")
        val c = phone("Phone C"); val e = phone("Phone D")
        setup(d, c, e, "second")
        val saved = d.await("two vaults") { it.homes.two }
        assertFalse(saved.homes.picking, "no picker after the vault is saved")
        assertEquals(1, saved.homes.front)
        assertEquals("violet", saved.homes.colour)
        assertEquals("gold", saved.homes.other)
        assertFalse(saved.homes.canAdd, "no (+) with two vaults")
        assertEquals("1", Files.readString(store(d).resolve("front")))
        assertEquals("violet", HomeColour.stored(Files.readAllBytes(store(d).resolve("homes/1/home.json"))))
        assertFalse(Files.exists(store(d).resolve("homes/1/new")))
        assertEquals("second", d.state.vaultName)
        assertTrue(d.state.entries.none { it.host == "first.example" }, "the second vault is its own")
        d.add("second.example", "two", "pw-2")

        d.add("bank.example", "sam", "pw-B")

        // The browser is answered by the vault in front and by no other (docs/APP-PROTOCOL.md "Homes").
        fun ask(vararg kv: Pair<String, Any?>) = BrowserRequests.handle(mapOf(*kv), d.model.browserActions)
        val gone = mapOf<String, Any?>("ok" to false, "error" to "gone")
        val home0 = store(d).resolve("homes/0"); val home1 = store(d).resolve("homes/1")
        val status = ask("type" to "status")
        @Suppress("UNCHECKED_CAST") val hs = status["homes"] as List<Map<String, Any?>>
        assertEquals(listOf<Any?>(1L, "violet", true, 0L, "gold", false), hs.flatMap { listOf(it["home"], it["colour"], it["active"]) })
        val m1 = hs[0]["mark"] as String; val m0 = hs[1]["mark"] as String
        assertTrue(m1.length == 16 && m0.length == 16 && m1 != m0, "each vault's mark")
        assertEquals(false, status["locked"])
        // (Recent is noted a moment after a row request: let it land before the files are compared.)
        val other = settledBytesUnder(home0)
        val bank = rows(ask("type" to "query", "host" to "bank.example"), "credentials").single() - "recent"
        assertEquals(mapOf<String, Any?>("username" to "sam", "password" to "pw-B", "mark" to m1), bank, "the open vault's login, with its mark and no home or colour")
        assertTrue(rows(ask("type" to "query", "host" to "first.example"), "credentials").isEmpty(), "the other vault's login is never found")
        assertTrue(rows(ask("type" to "find", "query" to "first"), "logins").isEmpty())
        assertEquals(listOf<Any?>("second.example", m1), rows(ask("type" to "find", "query" to "second"), "logins").single().let { listOf(it["site"], it["mark"]) })
        // A request about a row with the other vault's mark, or with a home's number: gone, and nothing is done.
        assertEquals(gone, ask("type" to "used", "host" to "bank.example", "username" to "sam", "mark" to m0))
        assertEquals(gone, ask("type" to "edit", "host" to "bank.example", "username" to "sam", "password" to "pw-X", "mark" to m0))
        assertEquals(gone, ask("type" to "edit", "host" to "bank.example", "username" to "sam", "password" to "pw-X", "home" to 0L))
        assertEquals(gone, ask("type" to "add-code", "host" to "bank.example", "username" to "sam", "text" to "JBSWY3DPEHPK3PXP", "mark" to m0))
        assertEquals(gone, ask("type" to "code-ask", "host" to "bank.example", "username" to "sam", "mark" to m0))
        assertTrue(d.state.entries.single { it.host == "bank.example" }.let { it.password == "pw-B" && it.totp == null }, "the open vault's login is as it was")
        // save names no vault: the open one takes it. A "home" in it is not read.
        assertEquals(mapOf<String, Any?>("ok" to true, "locked" to false), ask("type" to "save", "host" to "fourth.example", "username" to "f", "password" to "pw-4", "home" to 0L))
        d.await("saved in the open vault") { s -> s.entries.any { it.host == "fourth.example" } }
        // With its own mark the row request is done, in the open vault.
        assertEquals(mapOf<String, Any?>("ok" to true, "locked" to false),
            ask("type" to "edit", "host" to "bank.example", "username" to "sam", "password" to "pw-B2", "mark" to m1))
        d.await("edited in the open vault") { s -> s.entries.single { it.host == "bank.example" }.password == "pw-B2" }
        assertEquals(true, ask("type" to "used", "host" to "bank.example", "username" to "sam", "mark" to m1)["ok"])
        // front while a vault is open: not done. A mark no vault here has: gone.
        assertEquals(mapOf<String, Any?>("ok" to false, "error" to "open"), ask("type" to "front", "mark" to m0))
        assertEquals(gone, ask("type" to "front", "mark" to "00000000deadbeef"))
        // The vault in front already: done, even with it open.
        assertEquals(true, ask("type" to "front", "mark" to m1)["ok"], "front for the vault in front is ok while it is open")
        assertTrue(d.state.unlocked)
        assertEquals(1, d.state.homes.front)
        Thread.sleep(500)
        assertEquals(other, settledBytesUnder(home0), "nothing the browser asked read into or wrote any file of the other vault")

        // Locked: front brings the other vault to the front; the answer is a fresh status, that vault first.
        d.lock()
        d.await("locked") { !it.unlocked && it.screen is Screen.Home }
        @Suppress("UNCHECKED_CAST") val fronted = ask("type" to "front", "mark" to m0)["homes"] as List<Map<String, Any?>>
        assertEquals(listOf<Any?>(m0, true, m1, false), fronted.flatMap { listOf(it["mark"], it["active"]) })
        d.await("the first vault in front") { it.homes.front == 0 && it.homes.colour == "gold" && it.screen is Screen.Home }
        val second = settledBytesUnder(home1)
        // Now every answer is the first vault's, and a row of the vault that was in front before is gone.
        assertEquals(mapOf<String, Any?>("username" to "sam", "password" to "pw-A", "mark" to m0),
            rows(ask("type" to "query", "host" to "bank.example"), "credentials").single() - "recent")
        assertTrue(rows(ask("type" to "query", "host" to "second.example"), "credentials").isEmpty())
        assertEquals(gone, ask("type" to "used", "host" to "bank.example", "username" to "sam", "mark" to m1), "the previous vault's row")
        assertEquals(gone, ask("type" to "edit", "host" to "bank.example", "username" to "sam", "password" to "pw-Y", "mark" to m1))
        assertEquals(true, ask("type" to "used", "host" to "bank.example", "username" to "sam", "mark" to m0)["ok"])
        assertEquals(mapOf<String, Any?>("ok" to true, "locked" to true), ask("type" to "save", "host" to "third.example", "username" to "t", "password" to "pw-3"))
        assertEquals(1, DesktopStore.unsyncedSaves(home0).size, "the vault in front took the save")
        Thread.sleep(500)
        assertEquals(second, settledBytesUnder(home1), "and no file of the other vault changed")

        // While a user check is up the vault in front stays in front: a click on the other vault's logo does nothing and
        // the browser's `front` is answered "busy". What was asked is done in the vault it was asked of.
        val busy = mapOf<String, Any?>("ok" to false, "error" to "busy")
        val tried = java.util.concurrent.CopyOnWriteArrayList<JsonObject>()
        val same = java.util.concurrent.CopyOnWriteArrayList<Any?>()
        fun during(body: () -> Unit) {
            tried.clear(); same.clear()
            d.platform.userCheck.answer = { d.model.switchHome(); tried.add(ask("type" to "front", "mark" to m1)); same.add(ask("type" to "front", "mark" to m0)["ok"]); true }
            try { body() } finally { d.platform.userCheck.answer = { true } }
        }
        fun stayed(what: String) {
            assertEquals(listOf<JsonObject>(busy), tried.toList(), "$what: the browser's front during the check is refused as busy")
            assertEquals(listOf<Any?>(true), same.toList(), "$what: front for the vault already in front is ok even then")
            assertEquals(0, d.state.homes.front, "$what: the vault in front is the same after the check")
            assertEquals("0", Files.readString(store(d).resolve("front")))
        }
        // The app's own Add form, locked (DesktopModel.approve): approved, it is saved in the vault it was filled in for.
        d.model.openAddLocked("form")
        d.screen<Screen.AddLocked>("the locked Add form")
        during {
            d.model.saveLocked("form.example", "f", "pw-form")
            assertTrue(eventually { DesktopStore.unsyncedSaves(home0).size + DesktopStore.unsyncedSaves(home1).size == 2 }, "the form's login is saved")
        }
        assertEquals(listOf(2, 0), listOf(DesktopStore.unsyncedSaves(home0).size, DesktopStore.unsyncedSaves(home1).size),
            "the form's login is in the vault that was in front when it was sent, never in the other vault's inbox")
        d.screen<Screen.Home>("saved from the form") { it.note == "Saved. Joins the vault at next unlock." }
        stayed("the Add form's save")
        d.model.get("form.example")
        assertEquals(listOf("pw-form"), d.screen<Screen.Home>("Get finds it in this vault") { it.found != null }.found!!.logins.map { it.password })
        d.model.done()
        d.screen<Screen.Home>("the locked home") { it.found == null }
        // The browser's save.
        var late: JsonObject? = null
        during { late = ask("type" to "save", "host" to "late.example", "username" to "l", "password" to "pw-late") }
        assertEquals(mapOf<String, Any?>("ok" to true, "locked" to true), late)
        stayed("a save from the browser")
        assertEquals(3, DesktopStore.unsyncedSaves(home0).size, "the save went to the vault in front")
        assertTrue(DesktopStore.unsyncedSaves(home1).isEmpty(), "and nothing to the other")
        // A lookup, and an edit, from the browser.
        var looked: JsonObject? = null
        during { looked = ask("type" to "query", "host" to "bank.example") }
        assertEquals(mapOf<String, Any?>("username" to "sam", "password" to "pw-A", "mark" to m0), rows(looked!!, "credentials").single() - "recent",
            "the lookup is answered by the vault it was asked of")
        stayed("a lookup from the browser")
        var edited: JsonObject? = null
        during { edited = ask("type" to "edit", "host" to "bank.example", "username" to "sam", "password" to "pw-Z", "mark" to m0) }
        assertEquals(true, edited!!["ok"], "the edit is taken: $edited")
        stayed("an edit from the browser")
        assertEquals(4, DesktopStore.unsyncedSaves(home0).size, "and waits in the vault it was asked of")
        assertTrue(DesktopStore.unsyncedSaves(home1).isEmpty())
        // Files dropped on the locked window: one check for them all, each saved in the vault they were dropped on.
        val drops = Files.createTempDirectory("drops")
        val dropped = (1..3).map { n -> drops.resolve("drop-$n.txt").also { Files.write(it, ByteArray(40_000) { n.toByte() }) } }
        fun inbox0() = Files.list(home0.resolve("inbox")).use { l -> l.toList().toSet() }
        val before = inbox0()
        // The check is passed, and the saves wait their turn behind other work: until the last file is saved the vault
        // in front stays (a click on the other vault's logo does nothing), and the files go where they were dropped.
        val io = DesktopModel::class.java.getDeclaredField("io").also { it.isAccessible = true }.get(d.model) as java.util.concurrent.ExecutorService
        val go = java.util.concurrent.CountDownLatch(1)
        val asked = java.util.concurrent.CountDownLatch(1)
        d.platform.userCheck.answer = { io.execute { go.await() }; asked.countDown(); true }
        try {
            d.model.filesDropped(dropped)
            assertTrue(asked.await(10, java.util.concurrent.TimeUnit.SECONDS), "the one check for the drop")
            Thread.sleep(300)
            d.model.switchHome()
            Thread.sleep(300)
            assertEquals(0, d.state.homes.front, "no other vault comes to the front between the check and the saves")
            assertEquals(busy, ask("type" to "front", "mark" to m1))
        } finally { go.countDown(); d.platform.userCheck.answer = { true } }
        assertTrue(eventually { DesktopStore.unsyncedSaves(home0).size + DesktopStore.unsyncedSaves(home1).size == 7 }, "the dropped files are saved")
        assertEquals(listOf(7, 0), listOf(DesktopStore.unsyncedSaves(home0).size, DesktopStore.unsyncedSaves(home1).size),
            "every dropped file is in the vault that was in front when they were dropped")
        assertEquals(0, d.state.homes.front)
        // (Four waiting again for what follows: the dropped files' saves are taken out.)
        d.screen<Screen.Home>("the drop's note") { it.note != null }
        (inbox0() - before).forEach { Files.deleteIfExists(it) }
        assertEquals(4, DesktopStore.unsyncedSaves(home0).size)

        // News of the vault that is not in front (automatic sync says whose it is) never touches what the one in front shows.
        val listener = DesktopModel::class.java.getDeclaredField("autoListener").also { it.isAccessible = true }.get(d.model) as com.vulti.engine.AutoSyncListener
        fun prefs() = Json.parseObject(Files.readString(d.platform.dataDir.resolve("settings.json")))
        listener.onMemberUpdated(1, 777L)
        assertTrue(eventually { (prefs()["member.updated.1"] as? Number)?.toLong() == 777L }, "the other vault's Updated is kept as its own: ${prefs().keys}")
        assertNull(prefs()["member.updated"], "the vault in front has no Updated stamped by the other vault's sync")
        listener.onNoLongerShared(1)
        assertTrue(eventually { prefs()["member.updated.1"] == null })
        Thread.sleep(300)
        d.state.let { st ->
            assertTrue(st.screen is Screen.Home && (st.screen as Screen.Home).note != "No longer shared" && st.hasMain && st.homes.front == 0,
                "\"No longer shared\" of the other vault is not shown over the vault in front (${st.screen})")
        }

        // An ask for a code made of one vault is not answered once another vault is in front.
        @Suppress("UNCHECKED_CAST")
        val askHome = DesktopModel::class.java.getDeclaredField("askHome").also { it.isAccessible = true }.get(d.model) as MutableMap<String, Int>
        askHome["ask-of-the-first-vault"] = 0
        assertEquals(mapOf<String, Any?>("ok" to true, "state" to "ended"), ask("type" to "code-ask-status", "id" to "ask-of-the-first-vault"),
            "its own vault in front: answered (it is over)")
        ask("type" to "front", "mark" to m1)
        d.await("the second vault in front") { it.homes.front == 1 }
        assertEquals(gone, ask("type" to "code-ask-status", "id" to "ask-of-the-first-vault"), "another vault in front: gone")

        // The second vault is in front, locked: the first vault's Inbox number is on its logo.
        d.await("the other vault's Inbox number") { it.homes.front == 1 && it.homes.otherInbox == 4 && it.unsynced == 0 }
        // Scan is not of a vault: phone A shows the first vault's code, and that vault comes to the front and opens.
        unlockScanned(d, a)
        val scanned = d.state
        assertEquals(listOf<Any?>(0, "gold", "violet", "home"), listOf(scanned.homes.front, scanned.homes.colour, scanned.homes.other, scanned.vaultName))
        assertEquals("0", Files.readString(store(d).resolve("front")))
        assertTrue(scanned.entries.any { it.host == "first.example" } && scanned.entries.none { it.host == "second.example" })
        d.await("the saves the browser made in it while it was locked") { s -> (s.entries.any { it.host == "third.example" } || s.pending.any { it.host == "third.example" }) &&
            (s.entries.any { it.host == "late.example" } || s.pending.any { it.host == "late.example" }) }

        // A click on the other vault's logo: the open vault locks first, and everything is the other vault's.
        d.model.switchHome()
        val front = d.await("the second vault in front, locked") { !it.unlocked && it.screen is Screen.Home && it.homes.front == 1 }
        assertTrue(eventually { a.link?.linked != true }, "the phone's link ended")
        a.lock()
        assertEquals("violet", front.homes.colour)
        assertEquals("gold", front.homes.other)
        assertEquals("1", Files.readString(store(d).resolve("front")))
        // A task of the vault that was in front ends only now: the window keeps the colour of the one in front.
        val pin = DesktopModel::class.java.getDeclaredField("pin").also { it.isAccessible = true }.get(d.model) as com.vulti.engine.HomePin
        val raised = d.state.raise
        pin.within(d.model.homes.home(0), flowing = false) { d.model.raise() }
        assertEquals("violet", d.await("a late task's change shown") { it.raise > raised }.homes.colour)
        d.model.get("second")
        assertEquals(listOf("second.example"), d.screen<Screen.Home>("Get is the front vault's") { it.found != null }.found!!.logins.map { it.site })
        d.model.done()
        d.model.get("first")
        d.screen<Screen.Home>("nothing of the other vault") { it.notFound != null }
        d.model.done()
        d.model.switchHome()
        d.await("and back") { it.homes.front == 0 && it.homes.colour == "gold" && it.screen is Screen.Home }

        // Delete the first vault: the second stays, in front, in its colour, with (+) back.
        assertTrue(deleteLine(false, false, otherVault = true).endsWith(" Your other vault on this device stays."))
        unlockHosted(d, a)
        d.model.deleteVault("DELETE")
        val after = d.await("one vault again") { !it.unlocked && it.screen is Screen.Home && !it.homes.two && it.homes.canAdd }
        assertEquals("violet", after.homes.colour)
        // No folder is renamed: the second vault stays homes/1, and `front` names it.
        assertEquals(1, after.homes.front)
        assertTrue(after.hasMain)
        assertTrue(eventually { !Files.exists(store(d).resolve("homes/0")) && Files.readString(store(d).resolve("front")) == "1" })
        assertFalse(Files.exists(store(d).resolve("homes/removing")))
        assertEquals("violet", HomeColour.stored(Files.readAllBytes(store(d).resolve("homes/1/home.json"))))
        unlockHosted(d, c, "second")
        assertTrue(d.state.entries.any { it.host == "second.example" } && d.state.entries.none { it.host == "first.example" })
        d.model.lock()
        d.await("locked") { !it.unlocked && it.screen is Screen.Home }
        // A restart: the vault is still homes/1, in front, in its colour, and opens.
        d.close()
        val d2 = Desk(net, d.name, dir = d.dir).also { desks += it }
        val again = d2.await("started again") { it.screen is Screen.Home && it.hasMain }
        assertTrue(!again.homes.two && again.homes.front == 1 && again.homes.colour == "violet" && !again.homes.unread)
        assertFalse(Files.exists(store(d2).resolve("homes/0")), "no homes/0 was made")
        d2.model.get("second")
        assertEquals(listOf("second.example"), d2.screen<Screen.Home>("Get still finds its login") { it.found != null }.found!!.logins.map { it.site })
        d2.model.done()
        unlockHosted(d2, c, "second")
        assertTrue(d2.state.entries.any { it.host == "second.example" } && d2.state.entries.none { it.host == "first.example" })
        d2.model.lock()
        d2.await("locked again, (+) offered") { !it.unlocked && it.screen is Screen.Home && it.homes.canAdd }
        // (+) then makes homes/0.
        d2.model.addAnotherVault(false)
        d2.await("the picker") { it.homes.picking }
        assertTrue(Files.exists(store(d2).resolve("homes/0/new")), "(+) makes homes/0")
        assertTrue(d2.state.homes.colour != "violet" && d2.state.homes.inUse == "violet")
        d2.model.colourPicked()
        d2.screen<Screen.VaultName>("the new vault's name")
        d2.model.done()
        d2.screen<Screen.Home>("back on the home")
        assertTrue(eventually { !Files.exists(store(d2).resolve("homes/0")) }, "cancelled: homes/0 goes")
        d2.await("the vault here, as before") { it.homes.front == 1 && it.homes.colour == "violet" && it.homes.canAdd }
    }
}
