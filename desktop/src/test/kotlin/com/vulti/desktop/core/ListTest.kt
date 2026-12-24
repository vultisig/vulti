package com.vulti.desktop.core

import com.vulti.engine.*
import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.FileRef
import uniffi.vulti_ffi.Item
import uniffi.vulti_ffi.SecondFactor
import uniffi.vulti_ffi.SetupSession
import uniffi.vulti_ffi.UnlockedVault
import uniffi.vulti_ffi.Vault
import uniffi.vulti_ffi.VaultLog
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The vault list: the core's (`list_model.rs`), which the engine answers with, beside the one that was written in
 * Kotlin ([ListBefore]), whichever is in use. Both list every ordinary vault alike; where they were made to differ
 * (docs/APP-UI.md "The list") both answers are here.
 */
class ListTest {
    private val names = listOf("bank", "Bank", "apple", "zoo", "Élan", "élan", "über", "Иван", "Ωmega", "한국", "10", "9", "a b", "a-b", "🫨", "tax return")
    private val hosts = listOf("bank.com", "www.bank.com", "login.bank.com", "bbc.co.uk", "apple.com", "Apple.com", "10.0.0.1", "localhost", "acme.okta.com", "foreflight.com", "", "zoo.example")
    private val folders = listOf("", "Taxes", "Taxes/2024", "taxes", "Photos/Trips", "Year 10", "Year 9", "École")

    private fun vault(r: Random): List<Entry> = List(r.nextInt(30)) { i ->
        val at = (1 + r.nextInt(5)).toULong()
        val e = Entry("e$i", "", "", "", listOf("", "a note", "Bank papers").random(r), false, at, at + r.nextInt(3).toULong(), false)
        when (r.nextInt(6)) {
            0 -> e.copy(file = FileRef(names.random(r), "${names.random(r)}.pdf", "", 10u, "b$i", "k$i", folder = folders.random(r)))
            1 -> {
                val kind = listOf("card", "identity", "wifi", "note", "secret", "ssh").random(r)
                e.copy(item = Item(kind, if (r.nextInt(3) == 0) "" else names.random(r), if (kind == "wifi") mapOf("ssid" to "Home 5G", "password" to "secret") else emptyMap(),
                    if (kind == "note") folders.random(r) else ""))
            }
            else -> e.copy(host = hosts.random(r), username = listOf("", "Bob", "bob", " bob", "amy@mail.example", "élan").random(r), password = "p",
                label = listOf("", "work", "other", "Kids", "kids", "Boat").random(r), retiredAt = if (r.nextInt(6) == 0) at else 0u,
                secondFactor = if (r.nextInt(4) == 0) SecondFactor("sms", "+1 555 0100") else null)
        }
    }

    private fun rows(s: List<ListSection>) = s.map { x -> x.letter to x.rows.map { r -> if (r is ListRow.Site) r.host to r.logins.map { it.id } else r.key to emptyList() } }
    private fun groups(g: List<LabelGroup>?) = g?.map { Triple(it.label, it.name, it.entries.map { e -> e.id }) }

    @Test fun `every ordinary vault is listed alike, by the core and by the Kotlin`() {
        val r = Random(3)
        repeat(3_000) {
            val v = vault(r)
            val folds = PasskeyFolds.of(v)
            val held = folds.held
            val query = listOf("", "", " ", "bank", "BANK.C", "é", "555 01", "5550100", "10", "a", "home", "zz", "papers").random(r)
            val sort = Sort.entries.random(r)
            val kind = Kind.entries.random(r)
            val some = v.filter { r.nextBoolean() }.mapTo(HashSet()) { it.id }
            val only = if (r.nextInt(3) == 0) some else null
            val used = v.shuffled(r).take(7).associate { it.id to r.nextLong(9) }
            val what = "case $it: \"$query\" $sort $kind"
            assertEquals(ListBefore.visibleEntries(v, query, sort, kind, only).map { it.id }, held.visible(query, sort, kind, only).map { it.id }, what)

            val shared = only != null && r.nextBoolean()
            // What is shared is never retired.
            val set = if (shared) only.filterTo(HashSet()) { id -> v.first { it.id == id }.retiredAt == 0uL } else only
            val old = ListBefore.listView(folds.listed, query, sort, kind, set, shared, used)
            val new = held.view(query, sort, kind, set, shared, used)
            assertEquals(old.visible.map { it.id }, new.visible.map { it.id }, what)
            assertEquals(old.flat.map { it.id }, new.flat.map { it.id }, what)
            assertEquals(old.recent.map { it.id }, new.recent.map { it.id }, what)
            assertEquals(old.recentIds, new.recentIds, what)
            assertEquals(rows(old.sections), rows(new.sections), what)
            assertEquals(groups(old.labels)?.map { it.second to it.third }, groups(new.labels)?.map { g -> g.second to g.third }, what)
            assertEquals(listOf(old.none, old.withFiles, old.kind, old.long), listOf(new.none, new.withFiles, new.kind, new.long), what)
            assertEquals(old.kindCounts.keys, new.kindCounts.keys, what)
            // The count beside All does not take the notes in while a search goes on.
            if (query.isBlank()) assertEquals(old.kindCounts, new.kindCounts, what)

            val host = hosts.random(r)
            assertEquals(ListBefore.siteLogins(v, host, used).map { it.id }, held.site(host, used).map { it.id }, "$what $host")
            val extra = folders.filterTo(HashSet()) { it.isNotEmpty() && r.nextInt(4) == 0 }
            val all = held.folders(extra)
            assertEquals(ListBefore.Tree.folders(v, extra), all)
            assertEquals(ListBefore.Tree.inOrder(all), uniffi.vulti_ffi.foldersInOrder(all.toList()))
            assertEquals(ListBefore.Tree.search(v, query).map { it.id }, held.filesFound(query).map { it.id }, what)
            for (f in folders) {
                assertEquals(ListBefore.Tree.subfolders(f, all), uniffi.vulti_ffi.foldersInside(f, all.toList()))
                assertEquals(ListBefore.Tree.filesIn(f, v).map { it.id }, held.filesIn(f).map { it.id })
                assertEquals(ListBefore.Tree.count(f, v), held.countIn(f))
                assertEquals(ListBefore.Tree.movedFiles(v, f, "Old/$f"), held.movedFiles(f, "Old/$f"))
                assertEquals(ListBefore.Tree.moved("Taxes/2024", f, "x"), uniffi.vulti_ffi.folderMoved("Taxes/2024", f, "x"))
                assertEquals(ListBefore.Tree.named("Taxes", "a/$f", all), uniffi.vulti_ffi.folderNamed("Taxes", "a/$f", all.toList(), null))
            }
        }
    }

    @Test fun `where the two were made to differ`() {
        fun both(title: String, before: String, now: String) {
            assertEquals(before, ListBefore.letterOf(title), title)
            assertEquals(now, uniffi.vulti_ffi.titleLetter(title), title)
        }
        both("\u200Bbank", "#", "B")
        both("\uFEFFbank", "#", "B")
        both("ẞ", "#", "S")
        both("Ⓐ", "A", "#")
        both("ǆ", "D", "#")
        both("ª", "A", "#")
        // A search of nothing but an invisible space is no search: the long list stays.
        val v = listOf(Entry("1", "bank.com", "", "p", "", false, 1u, 1u, false))
        assertTrue(!ListBefore.listView(v, "\u200B", Sort.NAME, Kind.ALL, null, false, emptyMap()).long)
        assertTrue(HeldList.of(v).view("\u200B", Sort.NAME, Kind.ALL, null, false, emptyMap()).long)
    }

    @Test fun `files are called alike`() {
        for (n in listOf(0L, 999, 1000, 999_499, 999_500, 3_950_000, 1_249_999, 5_000_000_000)) assertEquals(ListBefore.fileSize(n), uniffi.vulti_ffi.fileSize(n.toULong(), "."))
        for (f in listOf("a.pdf", ".x", "a", "a.", "a b.tar.gz", "a.my file")) assertEquals(f.substringAfterLast('.', "").takeIf { it.isNotEmpty() && it.length < f.length - 1 }.orEmpty().uppercase(), uniffi.vulti_ffi.fileType(f))
    }

    private fun realVault(): Pair<Vault, UnlockedVault> {
        val ids = listOf<UByte>(1u, 2u, 3u)
        val setup = ids.map { SetupSession(it, ByteArray(32) { 7 }) }
        val dealings = setup.map { it.dealing() }
        val shares = ids.map { me -> setup[me.toInt() - 1].finalize(dealings, ids.zip(setup).associate { (d, s) -> d to s.shareFor(me) }) }
        val vault = Vault.create(shares[0])
        val c = vault.unlockChallenge()
        return vault to vault.unlock(shares[0].publicShares(), listOf(shares[0].partialUnlock(c), shares[1].partialUnlock(c)))
    }

    /** [VaultSession.lock] destroys the unlocked vault: a list a screen still has must hold nothing of it, at once and not when it is collected. */
    @Test fun `a list asked from several threads is empty once its vault is locked`() {
        val (vault, unlocked) = realVault()
        val log = VaultLog()
        repeat(50) { i -> log.add(unlocked.sealEntry(vault, Entry("%032x".format(i), "site$i.com", "me", "p", "", false, 1u, 1u, false))) }
        val held = HeldList.of(unlocked.reconcile(vault, log, 9u))
        fun asked(q: String) = held.view(q, Sort.NAME, Kind.ALL, null, false, emptyMap()).visible.size
        assertEquals(50, asked(""))
        val stop = java.util.concurrent.atomic.AtomicBoolean()
        val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
        val seen = List(4) { t -> pool.submit<Set<Int>> { HashSet<Int>().also { while (!stop.get()) it += asked("site".take(1 + t)) } } }
        Thread.sleep(50)
        unlocked.destroy()
        assertEquals(0, asked(""))
        assertEquals(0, asked("site"))
        stop.set(true)
        // Before, during and after: the whole list or none of it, and no thread failed.
        for (s in seen) assertTrue((s.get() - setOf(0, 50)).isEmpty())
        pool.shutdown()
        assertTrue(held.site("site1.com", emptyMap()).isEmpty() && held.folders(emptySet()).isEmpty())
    }

    /**
     * What a change of the vault and a key press cost, median of nine, on a real vault:
     * `./gradlew test --tests '*ListTest*' -Pvulti.core=release -Dvulti.time=1 -i` after `cargo build --release -p vulti-ffi`.
     */
    @Test fun `how long a list takes`() {
        if (System.getProperty("vulti.time") == null) return
        val r = Random(5)
        fun median(what: () -> Unit): Double {
            repeat(9) { what() }
            return List(9) { val a = System.nanoTime(); what(); System.nanoTime() - a }.sorted()[4] / 1e6
        }
        for (n in listOf(1_000, 10_000)) {
            val (vault, unlocked) = realVault()
            val log = VaultLog()
            repeat(n) { i ->
                val e = Entry("%016x%016x".format(r.nextLong(), r.nextLong()), "", "", "", "", false, (1 + r.nextInt(99_999)).toULong(), 100_000u, false)
                log.add(unlocked.sealEntry(vault, when (i % 12) {
                    0 -> e.copy(file = FileRef("${names.random(r)} $i", "$i.pdf", "", 10u, "b$i", "k$i", folder = folders.random(r)))
                    1 -> e.copy(item = Item(listOf("card", "note", "wifi").random(r), "${names.random(r)} $i", emptyMap(), ""))
                    else -> e.copy(host = "site${r.nextInt(n)}.com", username = "user${r.nextInt(n / 4)}@mail.example", password = "p", label = listOf("", "work", "home").random(r))
                }))
            }
            val contents = unlocked.reconcile(vault, log, 200_000u)
            val v = contents.entries
            check(v.size > n * 9 / 10) { "${v.size} entries" } // one login a site and username
            fun line(what: String, core: () -> Unit, kotlin: () -> Unit) {
                val (a, b) = median(core) to median(kotlin)
                println("time $n entries, $what: core %.2f ms, Kotlin %.2f ms".format(a, b))
            }
            fun old(q: String, s: Sort) = ListBefore.listView(v, q, s, Kind.ALL, null, false, emptyMap())
            // A copy of the list is another state to the engine: the index is made again.
            line("a change: the index and the first list", { HeldList.of(contents.copy(entries = ArrayList(v))).view("", Sort.NAME, Kind.ALL, null, false, emptyMap()) }, { old("", Sort.NAME) })
            val held = HeldList.of(contents)
            // Another search before each, so the core does not answer with the last one's rows.
            for ((q, s) in listOf("" to Sort.NAME, "s" to Sort.NAME, "si" to Sort.NAME, "site12" to Sort.NAME, "zz" to Sort.NAME, "" to Sort.NEWEST, "" to Sort.LABEL, "" to Sort.USERNAME))
                line("\"$q\" by ${s.name.lowercase()}", { held.view("\u0001", s, Kind.ALL, null, false, emptyMap()); held.view(q, s, Kind.ALL, null, false, emptyMap()) }, { old(q, s) })
            val word = "site12.com"
            line("\"$word\" letter by letter, all ten", { for (i in 1..word.length) held.view(word.take(i), Sort.NAME, Kind.ALL, null, false, emptyMap()) }, { for (i in 1..word.length) old(word.take(i), Sort.NAME) })
        }
    }
}
