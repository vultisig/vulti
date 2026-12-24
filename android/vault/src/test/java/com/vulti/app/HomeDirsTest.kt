package com.vulti.app

import com.vulti.engine.HomeNames
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** The phone's homes on disk (FileStore.kt `HomeDirs`; docs/APP-PROTOCOL.md "Homes"): the move into homes/0, and a second home. */
class HomeDirsTest {
    private val root = File(Files.createTempDirectory("vh").toFile(), "vulti")
    private fun names(dir: File) = dir.list().orEmpty().toSet()

    /** A phone from before homes: everything at the root. */
    private fun flat() {
        File(root, "slots").mkdirs()
        File(root, "slots/aa").writeBytes(byteArrayOf(1))
        File(root, "inbox").mkdirs()
        File(root, "inbox/one").writeBytes(byteArrayOf(2))
        File(root, "blobs").mkdirs()
        File(root, "main.vault").writeBytes(byteArrayOf(3, 1, 4))
        File(root, "quick.bin").writeBytes(byteArrayOf(5, 5))
        File(root, "member.json").writeBytes("{}".toByteArray())
        File(root, "tailcat.json").writeBytes(byteArrayOf(1, 1))
        File(root, "later-file").writeBytes(byteArrayOf(9))
        File(root, "half.tmp").writeBytes(byteArrayOf(0))
    }

    @Test fun aPhoneFromBeforeHomesMovesIntoHomeZero() {
        flat()
        val h = HomeDirs(root)
        h.moveIn()
        assertEquals("the device's own stay at the root", setOf("homes", "tailcat.json", "later-file"), names(root))
        assertEquals(setOf("slots", "inbox", "blobs", "main.vault", "quick.bin", "member.json"), names(File(root, "homes/0")))
        assertTrue(h.has(0) && !h.has(1))
        assertArrayEquals(byteArrayOf(3, 1, 4), File(root, "homes/0/main.vault").readBytes())
        assertArrayEquals(byteArrayOf(1), File(root, "homes/0/slots/aa").readBytes())
        assertArrayEquals(byteArrayOf(1, 1), h.loadTailcat())
        assertArrayEquals(byteArrayOf(3, 1, 4), h.open(0).loadMain())
        assertArrayEquals(byteArrayOf(5, 5), h.open(0).loadQuick())
        // The next start changes nothing.
        val before = names(File(root, "homes/0"))
        HomeDirs(root).moveIn()
        assertEquals(before, names(File(root, "homes/0")))
        assertEquals(setOf("homes", "tailcat.json", "later-file"), names(root))
    }

    @Test fun aMoveCutShortIsFinished() {
        flat()
        // Half moved; and one plain file on both sides: both stay where they are.
        File(root, "homes/0").mkdirs()
        File(root, "slots").renameTo(File(root, "homes/0/slots"))
        File(root, "homes/0/quick.bin").writeBytes(byteArrayOf(7))
        File(root, "homes/dead.tmp").mkdirs()
        HomeDirs(root).moveIn()
        assertEquals(setOf("homes", "tailcat.json", "later-file", "quick.bin"), names(root))
        assertEquals(setOf("0", "moved"), names(File(root, "homes")))
        assertEquals(setOf("slots", "inbox", "blobs", "main.vault", "quick.bin", "member.json"), names(File(root, "homes/0")))
        assertArrayEquals("homes/0 keeps its own", byteArrayOf(7), File(root, "homes/0/quick.bin").readBytes())
        assertArrayEquals("and the root's copy is never deleted", byteArrayOf(5, 5), File(root, "quick.bin").readBytes())
    }

    @Test fun aRealSlotAtTheRootJoinsTheFillersHomeZeroHas() {
        File(root, "slots/deep").mkdirs()
        File(root, "slots/real").writeBytes(byteArrayOf(7, 7))
        File(root, "slots/deep/more").writeBytes(byteArrayOf(8))
        File(root, "homes/0/slots").mkdirs()
        File(root, "homes/0/slots/filler-a").writeBytes(byteArrayOf(1))
        File(root, "homes/0/slots/filler-b").writeBytes(byteArrayOf(2))
        val h = HomeDirs(root)
        h.moveIn()
        assertFalse(h.stuck())
        assertEquals(setOf("filler-a", "filler-b", "real", "deep"), names(File(root, "homes/0/slots")))
        assertArrayEquals(byteArrayOf(7, 7), File(root, "homes/0/slots/real").readBytes())
        assertArrayEquals(byteArrayOf(8), File(root, "homes/0/slots/deep/more").readBytes())
        assertFalse("the root's directory goes once it is empty", File(root, "slots").exists())
        assertEquals(setOf("filler-a", "filler-b", "real"), h.open(0).slotNames().toSet())
    }

    @Test fun aSlotBothHaveStaysAtTheRootAndStorageIsUnread() {
        File(root, "slots").mkdirs()
        File(root, "slots/same").writeBytes(byteArrayOf(7))
        File(root, "slots/real").writeBytes(byteArrayOf(5))
        File(root, "homes/0/slots").mkdirs()
        File(root, "homes/0/slots/same").writeBytes(byteArrayOf(1))
        val h = HomeDirs(root)
        h.moveIn()
        assertTrue(h.stuck())
        assertEquals(setOf("same"), names(File(root, "slots")))
        assertArrayEquals(byteArrayOf(7), File(root, "slots/same").readBytes())
        assertArrayEquals(byteArrayOf(1), File(root, "homes/0/slots/same").readBytes())
        assertEquals(setOf("same", "real"), names(File(root, "homes/0/slots")))
        // No move failed (a name both have is not a failure): the move is marked done, and nothing moves again.
        assertTrue(File(root, "homes/moved").isFile)
        File(root, "homes/0/slots/same").delete()
        HomeDirs(root).moveIn()
        assertTrue("still unread: what stayed is never moved in later", HomeDirs(root).stuck())
        assertFalse(File(root, "homes/0/slots/same").exists())
        // The way out: Set aside. The root's slots are renamed, kept, and never read again.
        assertTrue(h.canSetAside())
        assertTrue(h.setAside())
        assertFalse(h.stuck())
        assertFalse(h.canSetAside())
        assertFalse(File(root, "slots").exists())
        assertArrayEquals("nothing is deleted", byteArrayOf(7), File(root, "slots.aside/same").readBytes())
        HomeDirs(root).moveIn()
        assertArrayEquals(byteArrayOf(7), File(root, "slots.aside/same").readBytes())
        assertFalse(File(root, "homes/0/slots/same").exists())
        // A `slots` at the root that is a plain file is unread too, is left alone, and can be set aside (a number added when the name is taken).
        val other = File(Files.createTempDirectory("vh").toFile(), "vulti").also { it.mkdirs() }
        File(other, "slots").writeBytes(byteArrayOf(1))
        File(other, "slots.aside").writeBytes(byteArrayOf(4))
        File(other, "main.vault").writeBytes(byteArrayOf(2))
        val o = HomeDirs(other)
        o.moveIn()
        assertTrue(o.stuck())
        assertArrayEquals(byteArrayOf(1), File(other, "slots").readBytes())
        assertFalse(File(other, "homes/0/slots").exists())
        assertTrue(o.canSetAside() && o.setAside() && !o.stuck())
        assertArrayEquals(byteArrayOf(4), File(other, "slots.aside").readBytes())
        assertArrayEquals(byteArrayOf(1), File(other, "slots.aside.2").readBytes())
        // Deleting the vault of homes/0 takes what was set aside with it.
        o.remove(0)
        assertFalse(File(other, "slots.aside").exists() || File(other, "slots.aside.2").exists() || File(other, "homes/0").exists())
    }

    @Test fun theNewMarkNamesItsFillers() {
        val h = HomeDirs(root)
        h.moveIn()
        h.open(1)
        h.setNew(1, true)
        assertNull("an empty mark has no list", h.newFillers(1))
        h.noteFillers(1, listOf("aa", "bb"))
        assertEquals("aa\nbb", File(root, "homes/1/new").readText())
        assertEquals(listOf("aa", "bb"), h.newFillers(1))
        assertTrue(h.isNew(1))
        h.setNew(1, false)
        assertNull(h.newFillers(1))
    }

    @Test fun aNewPhoneHasNothingToMove() {
        val h = HomeDirs(root)
        h.moveIn()
        assertEquals("only the mark that the move has run", setOf("moved"), names(File(root, "homes")))
        assertEquals(0L, File(root, "homes/moved").length())
        assertNull(h.loadFront())
        // A bare folder is not a home: one with its slots, or the (+) mark, is.
        h.open(0)
        assertTrue(File(root, "homes/0").isDirectory)
        assertFalse(h.has(0))
        File(root, "homes/0/slots").mkdirs()
        assertTrue(h.has(0))
        File(root, "homes/1/inbox").mkdirs()
        File(root, "homes/1/inbox/late").writeBytes(byteArrayOf(1))
        assertFalse("a folder a late write left is not a home", h.has(1))
        HomeDirs(root).moveIn()
        assertTrue("and no start removes it", File(root, "homes/1/inbox/late").isFile)
        h.setNew(1, true)
        assertTrue(h.has(1))
        h.drop(1)
        assertFalse(File(root, "homes/1").exists())
    }

    @Test fun aSecondHomeFrontInfoNewAndRemoveWithNoRename() {
        val h = HomeDirs(root)
        h.moveIn()
        val zero = h.open(0)
        val one = h.open(1)
        File(root, "homes/0/slots").mkdirs(); File(root, "homes/1/slots").mkdirs()
        zero.saveMain(byteArrayOf(1))
        one.saveMain(byteArrayOf(2))
        h.setNew(1, true)
        assertTrue(h.isNew(1) && !h.isNew(0) && File(root, "homes/1/" + HomeNames.NEW).isFile)
        h.setNew(1, false)
        assertFalse(h.isNew(1))
        h.saveInfo(1, """{"v":1,"colour":"teal"}""".toByteArray())
        assertEquals("""{"v":1,"colour":"teal"}""", File(root, "homes/1/home.json").readText())
        h.saveFront("1".toByteArray())
        assertEquals("1", File(root, "front").readText())
        assertEquals("1", String(h.loadFront()!!))
        // Each home's files are its own.
        assertArrayEquals(byteArrayOf(1), h.open(0).loadMain())
        assertArrayEquals(byteArrayOf(2), h.open(1).loadMain())
        // Delete of home 0: its folder goes; homes/1 stays homes/1, and the store made for it is the same.
        h.remove(0)
        assertEquals("no note is left once the folder is gone", setOf("1", "moved"), names(File(root, "homes")))
        assertTrue(h.has(1) && !h.has(0))
        assertTrue(h.open(1) === one)
        assertArrayEquals(byteArrayOf(2), one.loadMain())
        // What was made for home 0 keeps its path: a late write lands where the removed folder was, never in homes/1.
        try { zero.saveMain(byteArrayOf(9)) } catch (e: java.io.IOException) { /* its folder is gone */ }
        assertArrayEquals(byteArrayOf(2), File(root, "homes/1/main.vault").readBytes())
        assertFalse("and that is not a home", h.has(0))
        // A restart: homes/1 alone.
        val again = HomeDirs(root)
        again.moveIn()
        assertTrue(again.has(1) && !again.has(0))
        assertArrayEquals(byteArrayOf(2), again.open(1).loadMain())
        assertEquals("""{"v":1,"colour":"teal"}""", String(again.loadInfo(1)!!))
        // (+) then makes homes/0, with nothing of the bare folder in it.
        again.drop(0)
        again.open(0); again.setNew(0, true)
        assertTrue(again.has(0) && again.isNew(0))
        assertNull(again.open(0).loadMain())
    }

    /** Either app calls `level` at every unlock, the decoy's too: a "Remove this vault" that outlived one would say it was the decoy. */
    @Test fun anyUnlockClearsTheNeverOpenedMark() {
        flat()
        val h = HomeDirs(root)
        h.moveIn()
        val files = h.open(1)
        files.createSlots(mapOf("aa" to byteArrayOf(1)))
        files.setUnopened(true)
        assertTrue("a (+) join marks it", files.unopened())
        val key = object : uniffi.vulti_ffi.DeviceKeyProvider { override fun ecdh(peerPublicKey: ByteArray) = ByteArray(32) }
        com.vulti.engine.Vaults(files, key, 1).level()
        assertFalse(files.unopened())
        assertFalse(File(root, "homes/1/unopened").exists())
    }

    /** Neither the mark nor the note can be written (as on a full disk): the vault goes all the same, and what stays is told. */
    @Test fun aRemovalThatCannotBeNotedStillRemoves() {
        flat()
        val h = HomeDirs(root)
        h.moveIn()
        h.open(1).saveMain(byteArrayOf(2))
        // A folder with something in it where each file would go: the write fails.
        fun block(f: File) { f.mkdirs(); File(f, "x").writeBytes(byteArrayOf(1)) }
        block(File(root, "homes/removing"))
        assertTrue("nothing of it is left", h.remove(1))
        assertFalse(File(root, "homes/1").exists())
        assertArrayEquals("the other vault is as it was", byteArrayOf(3, 1, 4), File(root, "homes/0/main.vault").readBytes())
        val again = HomeDirs(root)
        again.moveIn()
        assertTrue("and it is not back after a restart", again.has(0) && !again.has(1))
        // A folder that will not let go of its files: said, never passed over.
        File(root, "homes/removing").deleteRecursively()
        h.open(1).saveMain(byteArrayOf(2))
        val slots = File(root, "homes/1/slots").apply { mkdirs() }
        File(slots, "aa").writeBytes(byteArrayOf(1))
        slots.setWritable(false)
        try { assertFalse("files are left: the person is told", h.remove(1)) } finally { slots.setWritable(true) }
        HomeDirs(root).moveIn()
        assertFalse("the next start finishes it", File(root, "homes/1").exists())
    }

    /** A removal that was cut short is finished by the next start, under its note; a note that names no home is dropped. */
    @Test fun aRemovalCutShortIsFinishedAtTheNextStart() {
        val h = HomeDirs(root)
        h.moveIn()
        File(root, "homes/0/slots").mkdirs(); File(root, "homes/1/slots").mkdirs()
        File(root, "homes/0/main.vault").writeBytes(byteArrayOf(1))
        File(root, "homes/1/main.vault").writeBytes(byteArrayOf(2))
        File(root, "homes/removing").writeText("junk")
        HomeDirs(root).moveIn()
        assertFalse("unknown content: the note is dropped", File(root, "homes/removing").exists())
        assertTrue("and nothing is removed", File(root, "homes/0/main.vault").isFile && File(root, "homes/1/main.vault").isFile)
        File(root, "homes/removing").writeText("7")
        HomeDirs(root).moveIn()
        assertTrue(!File(root, "homes/removing").exists() && File(root, "homes/0/main.vault").isFile && File(root, "homes/1/main.vault").isFile)
        // A number alone, as an earlier build wrote: dropped too, with nothing removed.
        File(root, "homes/removing").writeText("1")
        HomeDirs(root).moveIn()
        assertTrue(!File(root, "homes/removing").exists() && File(root, "homes/0/main.vault").isFile && File(root, "homes/1/main.vault").isFile)
        // The note with its id, and the folder that holds that id: the start finishes it.
        File(root, "homes/1/removing").writeText(REMOVAL)
        File(root, "homes/removing").writeText("1 $REMOVAL")
        val again = HomeDirs(root)
        again.moveIn()
        assertFalse(File(root, "homes/1").exists())
        assertFalse(File(root, "homes/removing").exists())
        assertTrue(again.has(0) && !again.has(1))
        assertArrayEquals(byteArrayOf(1), File(root, "homes/0/main.vault").readBytes())
    }

    /**
     * The removal note names the folder by an id that is also in it: a home
     * made under the number since is never taken for the doomed one.
     */
    /** A folder whose removal was cut short (it holds the removal note's id) is no home, and a home made under its number has nothing of it. */
    @Test fun aFolderHalfRemovedIsNoHome() {
        File(root, "homes/0/slots").mkdirs()
        File(root, "homes/0/slots/share").writeBytes(byteArrayOf(9))
        File(root, "homes/0/main.vault").writeBytes(byteArrayOf(2))
        File(root, "homes/0/removing").writeText(REMOVAL)
        val note = File(root, "homes/removing")
        val h = HomeDirs(root)
        assertTrue(h.has(0))
        note.writeText("0 $REMOVAL")
        assertFalse("the folder the removal note names, holding its id, is no home", h.has(0))
        note.writeText("0 ffffffffffffffffffffffffffffffff")
        assertTrue("another removal's note says nothing of it", h.has(0))
        note.writeText("1 $REMOVAL")
        assertTrue("nor one for the other number", h.has(0))
        note.writeText("0 $REMOVAL")
        h.made(0)
        assertFalse("a home made under the number starts with nothing of what was being removed",
            File(root, "homes/0/main.vault").exists() || File(root, "homes/0/slots/share").exists() || note.exists())
    }

    @Test fun aRemovalNoteNeverTakesAHomeMadeSince() {
        val note = File(root, "homes/removing")
        val h = HomeDirs(root)
        h.moveIn()
        File(root, "homes/0/slots").mkdirs()
        File(root, "homes/0/main.vault").writeBytes(byteArrayOf(1))
        // A note left for home 1 (its removal was never finished): making a home under the number ends it.
        note.writeText("1 $REMOVAL")
        h.made(1)
        assertFalse("a home made under the number ends the removal noted for it", note.exists())
        h.open(1); h.setNew(1, true)
        File(root, "homes/1/slots").mkdirs()
        File(root, "homes/1/slots/share").writeBytes(byteArrayOf(9))
        File(root, "homes/1/main.vault").writeBytes(byteArrayOf(4, 5, 6))
        h.setNew(1, false)
        // A note for another number is not touched by it.
        note.writeText("0 $REMOVAL")
        h.made(1)
        assertTrue(note.exists())
        // And were a note for it there all the same: the folder does not hold its id, so a start removes nothing.
        note.writeText("1 $REMOVAL")
        val again = HomeDirs(root)
        again.moveIn()
        assertTrue("the vault saved since is still here", again.has(1) && again.has(0))
        assertArrayEquals(byteArrayOf(4, 5, 6), File(root, "homes/1/main.vault").readBytes())
        assertArrayEquals(byteArrayOf(9), File(root, "homes/1/slots/share").readBytes())
        assertFalse("the note is dropped", note.exists())
        // Another removal's id in the folder is not this note's either.
        File(root, "homes/1/removing").writeText("ffffffffffffffffffffffffffffffff")
        note.writeText("1 $REMOVAL")
        HomeDirs(root).moveIn()
        assertTrue(File(root, "homes/1/main.vault").isFile && !note.exists())
        File(root, "homes/1/removing").delete()
        // Delete vault: the id in the folder and the note go with it.
        val last = HomeDirs(root)
        last.moveIn()
        last.remove(1)
        assertFalse(File(root, "homes/1").exists() || note.exists())
        assertTrue(last.has(0))
    }

    /**
     * The move runs once. What a per-home name holds at the root after it is
     * never moved into a home, and goes with the vault of homes/0.
     */
    @Test fun afterTheMoveNothingAtTheRootIsEverMovedIntoAHome() {
        flat()
        // One name both have: the root's copy stays there (a leftover of the vault moved in).
        File(root, "homes/0").mkdirs()
        File(root, "homes/0/quick.bin").writeBytes(byteArrayOf(7))
        val h = HomeDirs(root)
        h.moveIn()
        assertTrue("marked: the move has run", File(root, "homes/moved").isFile)
        assertEquals("plain and empty", 0L, File(root, "homes/moved").length())
        assertArrayEquals("the leftover is untouched", byteArrayOf(5, 5), File(root, "quick.bin").readBytes())
        // A second vault; then the first is deleted. The second stays homes/1.
        File(root, "homes/1/slots").mkdirs()
        h.open(1).saveMain(byteArrayOf(8, 8))
        h.open(1).saveQuick(byteArrayOf(6))
        h.remove(0)
        assertFalse("the deleted vault's leftover at the root went with it", File(root, "quick.bin").exists())
        assertTrue(File(root, "homes/moved").isFile)
        // Something of the old vault turns up at the root later (a restore, another process): it is no home's.
        File(root, "main.vault").writeBytes(byteArrayOf(3, 1, 4))
        File(root, "inbox").mkdirs()
        File(root, "inbox/old-save").writeBytes(byteArrayOf(2))
        File(root, "passkeys.json").writeBytes("[]".toByteArray())
        val again = HomeDirs(root)
        again.moveIn()
        assertFalse("no slot file among them: storage reads", again.stuck())
        assertTrue(again.has(1) && !again.has(0))
        assertFalse("no homes/0 was made for them", File(root, "homes/0").exists())
        assertArrayEquals("homes/1 is the second vault, as it was", byteArrayOf(8, 8), again.open(1).loadMain())
        assertArrayEquals(byteArrayOf(6), again.open(1).loadQuick())
        assertFalse("nothing of the old vault went into its inbox", File(root, "homes/1/inbox/old-save").exists())
        assertFalse(File(root, "homes/1/passkeys.json").exists())
        assertArrayEquals("and it stays at the root, untouched", byteArrayOf(3, 1, 4), File(root, "main.vault").readBytes())
        assertTrue(File(root, "inbox/old-save").isFile)
        // (+) makes homes/0 for another vault: still nothing of the root is moved into it.
        File(root, "homes/0/slots").mkdirs()
        HomeDirs(root).moveIn()
        assertEquals(setOf("slots"), names(File(root, "homes/0")))
        // Deleting homes/1 leaves the root alone; deleting the vault of homes/0 clears it.
        again.remove(1)
        assertTrue(File(root, "main.vault").isFile)
        again.remove(0)
        assertFalse(File(root, "main.vault").exists() || File(root, "inbox").exists() || File(root, "passkeys.json").exists())
    }

    /** A phone from before homes with something under every name it could have, each with bytes of its own. */
    private fun everything(root: File) {
        for (n in HomeNames.PER_HOME) {
            if (n in setOf("slots", "blobs", "inbox", "member")) {
                File(root, "$n/deep").mkdirs()
                for (f in listOf("one", "two", "deep/three")) File(root, "$n/$f").writeText("$n $f")
            } else {
                root.mkdirs()
                File(root, n).writeText("bytes of $n")
            }
        }
        File(root, "tailcat.json").writeText("the device's own")
    }

    /** Every file under [root], by path, with what it holds. */
    private fun files(root: File): Map<String, String> =
        root.walkTopDown().filter { it.isFile }.associate { it.relativeTo(root).invariantSeparatorsPath to it.readText() }

    /** What a move that ran through leaves of [before]. */
    private fun moved(before: Map<String, String>) =
        before.mapKeys { if (it.key == "tailcat.json" || it.key.startsWith("homes/")) it.key else "homes/0/${it.key}" } + ("homes/moved" to "")

    /** The move cut after every one of its steps: the next start ends where one that ran through does, and the start after it changes nothing. */
    @Test fun aMoveCutAfterAnyStepIsFinished() {
        // The steps of [HomeDirs.moveIn], in its order.
        fun steps(root: File): List<() -> Unit> {
            val homes = File(root, "homes")
            val move = HomeNames.PER_HOME.map { n -> { assertTrue(File(root, n).renameTo(File(homes, "0/$n"))) } }
            return listOf({ assertTrue(homes.mkdir()) }, { assertTrue(File(homes, "0").mkdir()) }) + move +
                listOf({ File(homes, "0123.tmp").writeText("") }, { assertTrue(File(homes, "0123.tmp").renameTo(File(homes, "moved"))) })
        }
        val count = HomeNames.PER_HOME.size + 4
        for (cut in 0..count) {
            val root = File(Files.createTempDirectory("vh").toFile(), "vulti")
            everything(root)
            val whole = moved(files(root))
            val all = steps(root)
            assertEquals(count, all.size)
            all.take(cut).forEach { it() }
            for (start in 1..2) {
                val h = HomeDirs(root)
                h.moveIn()
                assertEquals("cut after step $cut, start $start", whole, files(root))
                assertTrue("cut after step $cut, start $start", h.has(0) && !h.has(1) && !h.stuck())
            }
            root.parentFile!!.deleteRecursively()
        }
    }

    /** The real move, its process killed while it runs: thousands of files join the folders homes/0 already has, so each is a step of its own. */
    @Test fun aMoveWhoseProcessIsKilledIsFinished() {
        val many = 1500
        var midway = 0
        val path = listOf(HomeDirs::class.java, HomeDirsTest::class.java, HomeNames::class.java, Unit::class.java)
            .map { File(it.protectionDomain.codeSource.location.toURI()).path }.distinct().joinToString(File.pathSeparator)
        for ((name, part) in listOf("slots" to 0.01, "slots" to 0.5, "blobs" to 0.1, "blobs" to 0.6, "inbox" to 0.2, "inbox" to 0.7)) {
            val root = File(Files.createTempDirectory("vh").toFile(), "vulti")
            everything(root)
            for (n in listOf("slots", "blobs", "inbox")) {
                for (f in 0 until many) File(root, "$n/f$f").writeText("$n $f")
                File(root, "homes/0/$n").mkdirs()
            }
            val whole = moved(files(root))
            val child = ProcessBuilder(File(System.getProperty("java.home"), "bin/java").path, "-cp", path, MoveChild::class.java.name, root.path)
                .redirectErrorStream(true).redirectOutput(File(root.parentFile, "child.log")).start()
            while (child.isAlive && (File(root, name).list()?.size ?: 0) > many * (1 - part)) { /* until it has moved that much */ }
            child.destroyForcibly().waitFor()
            val log = File(root.parentFile, "child.log").readText()
            assertEquals("the child ran", "", log)
            if (!File(root, "homes/moved").exists() && files(File(root, "homes/0")).isNotEmpty()) midway++
            val h = HomeDirs(root)
            h.moveIn()
            assertEquals("killed at $part of $name", whole, files(root))
            assertTrue(h.has(0) && !h.has(1) && !h.stuck())
            root.parentFile!!.deleteRecursively()
        }
        assertTrue("the kill came in the middle of the move at least once", midway > 0)
        println("killed in the middle of the move in $midway of 6 runs")
    }

    /** A move that failed writes no mark and is run again by the next start; Set aside is not offered for it. */
    @Test fun aMoveThatFailedIsNotMarkedAndIsRunAgain() {
        File(root, "slots").mkdirs()
        File(root, "slots/real").writeBytes(byteArrayOf(7))
        File(root, "main.vault").writeBytes(byteArrayOf(3))
        val zero = File(root, "homes/0").also { it.mkdirs() }
        zero.setWritable(false)
        val h = HomeDirs(root)
        val threw = try { h.moveIn(); false } catch (e: java.io.IOException) { true }
        zero.setWritable(true)
        org.junit.Assume.assumeTrue("this file system refused the move into a folder that cannot be written", threw)
        assertTrue(h.stuck())
        assertFalse("not done", File(root, "homes/moved").exists())
        assertFalse("nothing to set aside: the move has not run to its end", h.canSetAside() || h.setAside())
        assertArrayEquals(byteArrayOf(7), File(root, "slots/real").readBytes())
        h.moveIn()
        assertFalse(h.stuck())
        assertTrue(File(root, "homes/moved").isFile)
        assertArrayEquals(byteArrayOf(7), File(root, "homes/0/slots/real").readBytes())
        assertArrayEquals(byteArrayOf(3), File(root, "homes/0/main.vault").readBytes())
    }

    private companion object { const val REMOVAL = "0123456789abcdef0123456789abcdef" }
}

/** One start's move, in a process of its own that [HomeDirsTest] kills. */
object MoveChild {
    @JvmStatic fun main(args: Array<String>) = HomeDirs(File(args[0])).moveIn()
}
