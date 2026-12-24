// The long list's pure logic (docs/APP-UI.md "Long lists", the engine's
// ListModel.kt, shared with Android) and Recent kept in the vault's sealed
// slot state (Store.kt).
package com.vulti.desktop.core

import com.vulti.desktop.platform.dev.SoftwareDeviceKey
import com.vulti.engine.FileTree
import com.vulti.engine.INDEX_FROM
import com.vulti.engine.PasswordImport
import com.vulti.engine.ListRow
import com.vulti.engine.RECENT_KEPT
import com.vulti.engine.RECENT_SHOWN
import com.vulti.engine.Recents
import com.vulti.engine.Sort
import com.vulti.engine.VaultState
import com.vulti.engine.Vaults
import com.vulti.engine.letterOf
import com.vulti.engine.mergeRecent
import com.vulti.engine.noting
import com.vulti.engine.recentOf
import com.vulti.engine.recentFirst
import com.vulti.engine.rowCount
import com.vulti.engine.sections
import com.vulti.engine.shownSite
import com.vulti.engine.siteLogins
import com.vulti.engine.titleOf
import com.vulti.engine.visibleEntries
import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.FileRef
import uniffi.vulti_ffi.Item
import uniffi.vulti_ffi.KeyShare
import uniffi.vulti_ffi.SetupSession
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LongListTest {
    private fun login(id: String, host: String, user: String = "") = Entry(id, host, user, "fake-$id", "", true, 1u, 1u, false)
    private fun file(id: String, label: String) =
        Entry(id, "", "", "", "", false, 1u, 1u, false, FileRef(label, "$label.pdf", "application/pdf", 10u, "blob-$id", "key-$id"))
    private fun item(id: String, title: String) = Entry(id, "", "", "", "", false, 1u, 1u, false, item = Item("note", title, emptyMap()))

    private fun byName(vararg e: Entry) = visibleEntries(e.toList(), "", Sort.NAME)

    /** A passkey's own entry is shown with its login: one row, and the login knows its passkey. */
    @Test fun aPasskeyIsShownWithItsLogin() {
        val pk = uniffi.vulti_ffi.passkeyCreate("example.com", "u1".toByteArray(), "alex", "", 1u)
        val passkey = login("pk", "example.com", "alex").copy(password = "", passkey = pk)
        val own = login("own", "other.example", "sam").copy(password = "",
            passkey = uniffi.vulti_ffi.passkeyCreate("other.example", "u2".toByteArray(), "sam", "", 1u))
        val mine = login("a", "login.example.com", "alex")
        val all = listOf(passkey, own, mine, login("b", "example.com", "sam"))
        val folds = com.vulti.engine.PasskeyFolds.of(all)
        // The list: the login once; a passkey with no login stays its own entry.
        assertEquals(listOf("a", "b", "own"), folds.listed.map { it.id }.sorted())
        assertEquals(mapOf("a" to listOf("pk")), folds.of.mapValues { e -> e.value.map { it.id } })
        assertEquals(listOf("a", "b"), siteLogins(folds.listed, "example.com").map { it.id })
        // Removed (deleted): the login alone. Without the login: its own entry again.
        assertTrue(com.vulti.engine.PasskeyFolds.of(listOf(passkey.copy(deleted = true), mine)).of.isEmpty())
        assertEquals(listOf("pk"), com.vulti.engine.PasskeyFolds.of(listOf(passkey, mine.copy(deleted = true))).listed.filter { !it.deleted }.map { it.id })
        // No passkey at all: the same list, untouched.
        val plain = listOf(mine)
        assertTrue(com.vulti.engine.PasskeyFolds.of(plain).listed === plain)
    }

    private fun filed(id: String, label: String, folder: String) =
        file(id, label).let { it.copy(file = it.file!!.copy(folder = folder)) }

    @Test fun retiredLoginsOnlyUnderSortRetired() {
        // SPEC.md 6.28: a retired login is in no sort, filter, section or site page but sort Retired.
        val live = login("a", "bank.com", "amy")
        val old = login("b", "bank.com", "bob").copy(retiredAt = 100u)
        val older = login("c", "shop.com", "cy").copy(retiredAt = 50u)
        val all = listOf(live, old, older)
        for (s in Sort.entries.filter { it != Sort.RETIRED }) assertEquals(listOf("a"), visibleEntries(all, "", s).map { it.id }, "sort $s")
        for (k in com.vulti.engine.Kind.entries) assertTrue(visibleEntries(all, "", Sort.NAME, k).none { it.retiredAt > 0uL }, "kind $k")
        assertEquals(listOf("b", "c"), visibleEntries(all, "", Sort.RETIRED).map { it.id }, "newest retired first")
        assertEquals(listOf("c"), visibleEntries(all, "cy", Sort.RETIRED, com.vulti.engine.Kind.CARDS).map { it.id }, "searchable, whatever the kind")
        assertEquals(listOf("a"), siteLogins(all, "bank.com").map { it.id }, "a site page leaves it out")
        assertEquals(1, rowCount(sections(visibleEntries(all, "", Sort.NAME))), "no site row made of a retired login")
        assertFalse(Sort.RETIRED in com.vulti.engine.shownSorts(listOf(live), Sort.NAME), "Retired not offered without one")
        assertTrue(Sort.RETIRED in com.vulti.engine.shownSorts(all, Sort.NAME) && Sort.RETIRED in com.vulti.engine.shownSorts(listOf(live), Sort.RETIRED))
        assertFalse(com.vulti.engine.listView(com.vulti.engine.PasskeyFolds.plain(listOf(live, old))).withFiles, "a retired login alone brings no filter")
    }

    @Test fun fileTreeFoldersMovesAndSearch() {
        val all = listOf(
            filed("t1", "Return 2025", "Taxes/2025"),
            filed("t2", "receipt", "Taxes"),
            filed("x2", "Other", "Taxes2"),
            file("top", "Lease"),
            login("l", "bank.com"),
        )
        // Folders: those files sit in, their parents, and the empty ones kept here.
        val folders = FileTree.folders(all, extra = setOf("Photos/Trips"))
        assertEquals(setOf("Taxes", "Taxes/2025", "Taxes2", "Photos", "Photos/Trips"), folders)
        assertEquals(listOf("Photos", "Taxes", "Taxes2"), FileTree.subfolders("", folders))
        assertEquals(listOf("top"), FileTree.filesIn("", all).map { it.id })
        assertEquals(2, FileTree.count("Taxes", all))
        assertEquals("Taxes", FileTree.parent("Taxes/2025"))
        assertEquals("2025", FileTree.name("Taxes/2025"))
        assertEquals("Taxes/2025", FileTree.join("Taxes", " 2025 "))

        // Rename carries what is inside; "Taxes2" only starts with the same letters.
        val renamed = FileTree.movedFiles(all, "Taxes", "Tax")
        assertEquals(mapOf("t1" to "Tax/2025", "t2" to "Tax"), renamed.associate { it.id to it.file!!.folder })
        // Delete moves what it held up one level: the subfolder keeps its name.
        val deleted = FileTree.movedFiles(all, "Taxes", "")
        assertEquals(mapOf("t1" to "2025", "t2" to ""), deleted.associate { it.id to it.file!!.folder })
        assertEquals("Photos", FileTree.moved("Photos/Trips", "Photos/Trips", "Photos"))

        // A name already in that folder is refused; "/" becomes "-"; a rename may keep its own name.
        assertEquals(null, FileTree.named("", "Taxes2", folders))
        assertEquals("Taxes/a-b", FileTree.named("Taxes", "a/b", folders))
        assertEquals("Taxes", FileTree.named("", "Taxes", folders, same = "Taxes"))
        assertEquals(null, FileTree.named("", "  ", folders))

        // A search looks in every folder, by label, file name or folder.
        assertEquals(listOf("t1"), FileTree.search(all, "2025").map { it.id })
        assertEquals(listOf("t1"), FileTree.search(all, "taxes/").map { it.id })
        assertEquals(setOf("t1", "t2", "x2"), FileTree.search(all, "taxes").map { it.id }.toSet())

        assertEquals("Delete folder \u201CTaxes\u201D?", FileTree.deleteTitle("Taxes"))
        assertEquals("Its 2 items move to Files. Nothing is deleted.", FileTree.deleteMessage("Taxes", all))
        assertEquals("Its 1 item moves to Taxes. Nothing is deleted.", FileTree.deleteMessage("Taxes/2025", all))
        assertEquals("It is empty.", FileTree.deleteMessage("Photos", all))
        assertEquals(listOf("", "Photos", "Photos/Trips", "Taxes", "Taxes/2025", "Taxes2"), FileTree.moveTargets(folders))
        // Folders alike but for case: a small letter first, as on Apple, never in the order of a hash set.
        val alike = listOf("aB", "AB", "Ab", "ab", "Taxes", "taxes", "TAXES", "\u00C9t\u00E9", "\u00E9t\u00E9", "\u0178", "\u00FF")
        val sorted = listOf("ab", "aB", "Ab", "AB", "taxes", "Taxes", "TAXES", "\u00E9t\u00E9", "\u00C9t\u00E9", "\u00FF", "\u0178")
        for (seed in 0..50) {
            val given = LinkedHashSet(alike.shuffled(kotlin.random.Random(seed)))
            assertEquals(sorted, FileTree.subfolders("", FileTree.folders(emptyList(), given)))
            assertEquals(sorted, FileTree.subfolders("", given))
            assertEquals(sorted.map { "x/$it" }, FileTree.subfolders("x", given.map { "x/$it" }.toSet()))
            assertEquals(listOf("") + sorted, FileTree.moveTargets(given))
        }
    }

    @Test fun notesSitInFoldersBesideFiles() {
        val note = com.vulti.engine.Items.newEntry("note", "Tax plan", emptyMap(), "# Tax plan\nfile in **April**", 1u, folder = " Taxes ")
        val card = com.vulti.engine.Items.newEntry("card", "Visa", emptyMap(), "", 1u, folder = "Taxes")
        assertEquals("Taxes", note.item!!.folder)
        assertEquals("", card.item!!.folder)
        val all = listOf(note, card)
        assertEquals(setOf("Taxes"), FileTree.folders(all))
        assertEquals(listOf(note.id), FileTree.filesIn("Taxes", all).map { it.id })
        assertEquals(1, FileTree.count("Taxes", all))
        assertEquals(mapOf(note.id to "Tax"), FileTree.movedFiles(all, "Taxes", "Tax").associate { it.id to it.item!!.folder })
        // A note is found by its text too; an edit keeps its folder.
        assertEquals(listOf(note.id), FileTree.search(all, "april").map { it.id })
        assertEquals("Taxes", com.vulti.engine.Items.edited(note, "Tax plan", emptyMap(), "new", 2u).item!!.folder)
    }

    @Test fun aStoredWwwSiteIsNamedSortedAndGroupedWithoutIt() {
        val w = login("w", "www.bank.com", "amy")
        val b = login("b", "bank.com", "bob")
        val secs = sections(byName(w, b, login("z", "zoo.com")))
        assertEquals("bank.com", titleOf(w))
        assertEquals(listOf("B", "Z"), secs.map { it.letter })
        val site = secs[0].rows.single() as ListRow.Site
        assertEquals("bank.com", site.host)
        assertEquals(listOf("w", "b"), siteLogins(listOf(w, b), "bank.com").map { it.id })
        assertEquals("www.com", shownSite("www.com"))
        assertEquals("bank.com", PasswordImport.newEntry("https://WWW.Bank.com/login", "u", "p").host)
    }

    @Test fun aSubdomainIsNamedSortedGroupedAndFoundByItsRootDomain() {
        val beta = login("beta", "beta.foreflight.com", "amy")
        val root = login("root", "foreflight.com", "bob")
        val uk = login("uk", "login.bbc.co.uk", "cy")
        val secs = sections(byName(beta, root, uk, login("a", "apple.com")))
        assertEquals("foreflight.com", titleOf(beta))
        assertEquals("bbc.co.uk", titleOf(uk))
        assertEquals(listOf("A", "B", "F"), secs.map { it.letter })
        val site = secs.first { it.letter == "F" }.rows.single() as ListRow.Site
        assertEquals("foreflight.com", site.host)
        assertEquals(setOf("beta", "root"), siteLogins(listOf(beta, root, uk), "beta.foreflight.com").map { it.id }.toSet())
        assertEquals(listOf("beta", "root"), visibleEntries(listOf(beta, root, uk), "foreflight", Sort.NAME).map { it.id })
        // Search goes by the root name: not a subdomain, not the suffix; a dotted query by the root domain.
        val three = listOf(beta, root, uk)
        assertEquals(listOf("beta", "root"), visibleEntries(three, "foreflight.com", Sort.NAME).map { it.id })
        assertEquals(emptyList(), visibleEntries(three, "beta", Sort.NAME).map { it.id })
        assertEquals(emptyList(), visibleEntries(three, "com", Sort.NAME).map { it.id })
        assertEquals(emptyList(), visibleEntries(three, "login", Sort.NAME).map { it.id })
        assertEquals(listOf("uk"), visibleEntries(three, "bbc", Sort.NAME).map { it.id })
        // Not a domain: shown as it is. What is stored keeps the whole site; an import's duplicates go by the root.
        assertEquals("localhost", shownSite("localhost"))
        assertEquals("192.168.1.1", shownSite("192.168.1.1"))
        assertEquals("beta.foreflight.com", PasswordImport.newEntry("https://beta.foreflight.com/login", "u", "p").host)
        assertEquals(com.vulti.engine.rootSiteKey("beta.foreflight.com"), com.vulti.engine.rootSiteKey("foreflight.com"))
    }

    @Test fun lettersFoldAccentsCaseAndWidth() {
        assertEquals("E", letterOf("école.example"))
        assertEquals("E", letterOf("Émile"))
        assertEquals("A", letterOf("  apple"))
        assertEquals("A", letterOf("Ａ")) // full width
        assertEquals("Z", letterOf("zoo"))
        assertEquals("#", letterOf("1password.example"))
        assertEquals("#", letterOf("_x"))
        assertEquals("#", letterOf(""))
        assertEquals("#", letterOf("Ωmega"))
    }

    @Test fun sectionsHashFirstThenAToZ() {
        val secs = sections(byName(login("1", "zeta.example"), login("2", "école.example"), login("3", "9gag.example"),
            login("4", "alpha.example"), file("5", "Lease"), item("6", "#notes")))
        assertEquals(listOf("#", "A", "E", "L", "Z"), secs.map { it.letter })
        assertEquals(setOf("3", "6"), secs[0].rows.map { (it as ListRow.One).entry.id }.toSet())
        assertEquals("2", (secs[2].rows.single() as ListRow.One).entry.id)
        assertEquals(6, rowCount(secs))
    }

    @Test fun oneRowPerSiteForTwoOrMoreLogins() {
        val list = byName(login("b", "mail.example", "zed"), login("a", "Mail.example", "amy"), login("c", "mail.example", "Bob"),
            login("d", "shop.example", "one"),
            file("f1", "mail.example"), file("f2", "mail.example"), item("i1", "Shop.example"))
        val secs = sections(list)
        val m = secs.single { it.letter == "M" }.rows
        val site = m.filterIsInstance<ListRow.Site>().single()
        assertEquals(listOf("a", "c", "b"), site.logins.map { it.id }, "by username, case-insensitive")
        // Files with the same title stay rows of their own.
        assertEquals(listOf("f1", "f2"), m.filterIsInstance<ListRow.One>().map { it.entry.id }.sorted())
        // One login of a site is its own row; an item titled like it does not join it.
        val s = secs.single { it.letter == "S" }.rows
        assertEquals(2, s.size)
        assertTrue(s.all { it is ListRow.One })
        assertEquals(listOf("a", "c", "b"), siteLogins(list, "MAIL.example").map { it.id })
        // The site page: recently used first, newest first, then the rest by username.
        assertEquals(listOf("b", "c", "a"), siteLogins(list, "mail.example", mapOf("c" to 10L, "b" to 20L, "d" to 30L)).map { it.id })
        // Site row keys never clash with entry ids.
        assertEquals(m.size, m.map { it.key }.toSet().size)
    }

    /** A locked Get lists a site's logins in the quick store's order: recently used first, the rest as they were. */
    @Test fun byRecentPutsTheUsedFirst() {
        val e = listOf(login("a", "x.example"), login("b", "x.example"), login("c", "y.example"), login("d", "x.example"))
        assertEquals(listOf("d", "b", "a", "c"), com.vulti.engine.byRecent(e, mapOf("b" to 5L, "d" to 9L)).map { it.id })
        assertEquals(e, com.vulti.engine.byRecent(e, emptyMap()))
    }

    @Test fun recentNewestFirstAtMostFive() {
        val shown = (1..8).map { login("e$it", "site$it.example") }
        val used = (1..8).associate { "e$it" to it.toLong() * 10 } + ("gone" to 1000L)
        assertEquals(listOf("e8", "e7", "e6", "e5", "e4"), recentOf(shown, used).map { it.id })
        assertEquals(RECENT_SHOWN, recentOf(shown, used).size)
        // Only what the current filter shows; a deleted entry drops out.
        assertEquals(listOf("e2", "e1"), recentOf(shown.take(2), used).map { it.id })
        assertTrue(recentOf(shown, emptyMap()).isEmpty())
    }

    /** A flat list (a search, a short vault, a filter): its Recent first, newest first, then the rest in their order. */
    @Test fun flatListPutsRecentFirst() {
        val shown = (1..6).map { login("e$it", "site$it.example") }
        val used = mapOf("e5" to 10L, "e2" to 20L, "gone" to 30L)
        assertEquals(listOf("e2", "e5", "e1", "e3", "e4", "e6"), recentFirst(shown, recentOf(shown, used)).map { it.id })
        assertEquals(shown, recentFirst(shown, emptyList()))
    }

    @Test fun notingKeepsTheNewestTwenty() {
        var used = emptyMap<String, Long>()
        for (i in 1..25) used = noting(used, "e$i", i.toLong())
        assertEquals(RECENT_KEPT, used.size)
        assertFalse("e5" in used)
        assertTrue("e6" in used && "e25" in used)
        // Opening one again moves it to the top, without growing.
        used = noting(used, "e6", 100)
        assertEquals(RECENT_KEPT, used.size)
        assertEquals(100L, used["e6"])
        assertEquals(mapOf("a" to 5L, "b" to 2L), mergeRecent(mapOf("a" to 5L, "b" to 1L), mapOf("a" to 3L, "b" to 2L)))
    }

    @Test fun longListOnlyWithNameNoSearchWholeVault() {
        val folds = com.vulti.engine.PasskeyFolds.plain(listOf(login("a", "mail.example")))
        fun long(sort: Sort, query: String, only: Set<String>? = null) = com.vulti.engine.listView(folds, query, sort, only = only).long
        assertTrue(long(Sort.NAME, ""))
        assertTrue(long(Sort.NAME, "  "))
        assertFalse(long(Sort.NEWEST, ""))
        assertFalse(long(Sort.RECENT, ""))
        assertFalse(long(Sort.NAME, "mail"))
        assertFalse(long(Sort.NAME, "", setOf("a")))
        assertEquals(40, INDEX_FROM)
    }

    // ---------------------------------------------------------- stored

    /** A real key share (a local three-device setup), for a slot state. */
    private fun share(): KeyShare {
        val ctx = ByteArray(32) { 7 }
        val s = (1..3).map { SetupSession(it.toUByte(), ctx) }
        val dealings = s.map { it.dealing() }
        return s[0].finalize(dealings, (1..3).associate { j -> j.toUByte() to s[j - 1].shareFor(1u) })
    }

    @Test fun recentInTheSlotStateRoundTrip() {
        val store = MemoryStore()
        val key = SoftwareDeviceKey.ephemeral().also { it.authorize(60_000) }
        val vaults = Vaults(store, key)
        val share = share().toBytes()
        val start = VaultState(share, mapOf(1 to byteArrayOf(1)), byteArrayOf(2), byteArrayOf(3))
        // No "recent" written while there is none, and a state without one loads.
        assertFalse(String(start.toBlob()).contains("recent"))
        assertTrue(VaultState.fromBlob(start.toBlob()).recent.isEmpty())
        val back = VaultState.fromBlob(start.withRecent(mapOf("a" to 5L, "b" to 7L)).toBlob())
        assertEquals(mapOf("a" to 5L, "b" to 7L), back.recent)

        val slot = vaults.slot("home")
        slot.save(start)
        assertTrue(slot.recent().isEmpty())
        slot.noteUsed("a", 100)
        slot.noteUsed("b", 200)
        // Not written on open.
        Recents.dropAll(store)
        assertTrue(vaults.slot("home").also { it.close() }.state!!.recent.isEmpty())
        slot.noteUsed("a", 100); slot.noteUsed("b", 200)
        // A save from an older copy of the state writes Recent as it is now.
        slot.save(start.with(names = mapOf(2 to "Phone")))
        Recents.dropAll(store)
        val reread = vaults.slot("home")
        assertEquals(mapOf("a" to 100L, "b" to 200L), reread.state!!.recent)
        assertEquals(mapOf(2 to "Phone"), reread.state!!.names)
        reread.close()
        // At lock: only Recent changes in the stored state.
        slot.noteUsed("c", 300)
        slot.saveRecent()
        Recents.dropAll(store)
        val locked = vaults.slot("home")
        assertEquals(mapOf("a" to 100L, "b" to 200L, "c" to 300L), locked.state!!.recent)
        assertEquals(mapOf(2 to "Phone"), locked.state!!.names)
        assertTrue(locked.state!!.share.contentEquals(share))
        locked.close()
        slot.close()
    }
}
