package com.vulti.desktop.core

import com.vulti.engine.*
import uniffi.vulti_ffi.*
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The importer: the core's (`password_import.rs`) beside the one that was written in Kotlin ([PasswordImportBefore]). */
class PasswordImportBeforeTest {
    /** All of a plan but the ids, which are random; or why there is none. */
    private fun says(f: () -> ImportPlan): Any = try {
        f().let { p -> listOf(p.count, p.duplicates, p.repeated, p.unusable, p.noPasswords, p.added, p.other, p.listed, p.entries.map { it.copy(id = "") }) }
    } catch (e: ImportException) { e.message!! }

    private fun core(csv: ByteArray, existing: List<Entry>): ImportPlan = try {
        planPasswordImport(csv, existing, 5uL).let { c ->
            val n = c.counts()
            ImportPlan(c.toSave(emptyList()), n.duplicates.toInt(), n.unusable.toInt(), n.repeated.toInt(), n.noPasswords, n.added.toInt(), n.other.toInt()).also { p ->
                assertEquals(p.count, n.new.toInt())
                assertEquals(p.listed, c.listed(500u).map { it.host to it.username })
            }
        }
    } catch (e: LoginImportException) {
        throw when (e) {
            is LoginImportException.NotText -> ImportException.notText
            is LoginImportException.NoColumns -> ImportException.noColumns
            is LoginImportException.Empty -> ImportException.empty
            is LoginImportException.TooLarge -> ImportException.tooLarge
        }
    }

    private val headers = listOf(
        "Title,URL,Username,Password,Notes,OTPAuth", "name,url,username,password,note", "url,username,password,httpRealm,formActionOrigin",
        "folder,favorite,type,name,notes,fields,reprompt,login_uri,login_username,login_password,login_totp",
        "username,username2,username3,title,password,note,url,category,otpUrl", "Name,Url,MatchUrl,Login,Pwd,Note,Folder",
        "url,url,username,email,password,pwd,notes", "a,b,c,d,e,f", "url,username", "", "\uFEFFWeb Site,User Name,Password,Comments",
    )
    private val cells = listOf(
        "", "", " ", "https://www.bank.com/login?x=1", "https://a.bank.com", "bank.com", "shop.example", "Router admin", "me", " ME ", "\u03C2", "\u03A3",
        "\u01C5", "\u01C6", "caf\u00E9", "cafe\u0301", "pw", " pw ", "\"p\"\"w,\"", "\"line\none\"", "\"pw\r\n\"", "GEZDGNBVGY3TQOJQ", "gezd gnbv gy3t qojq",
        "otpauth://totp/Bank:me?secret=GEZDGNBV", "otpauth://hotp/x?secret=GEZDGNBV", "\"GEZDGNBV\nnot a key!\"", "TFC:Keeper", "\"open", "a\"b", "\u200B",
    )

    @Test fun `random files have one plan, by the core and by the Kotlin`() {
        val random = Random(1)
        var planned = 0
        repeat(10_000) { i ->
            val header = headers[i % headers.size]
            val n = maxOf(6, header.split(",").size)
            val csv = buildString {
                if (header.isNotEmpty()) append(header).append('\n')
                repeat(random.nextInt(6)) {
                    append(List(n - 1 + random.nextInt(4)) { cells.random(random) }.joinToString(",")).append(listOf("\n", "\r\n", "\r").random(random))
                }
            }.toByteArray() + (if (i % 50 == 0) byteArrayOf(-1) else byteArrayOf())
            val first = try { PasswordImportBefore.plan(csv, emptyList(), 5).entries } catch (e: ImportException) { emptyList() }
            planned += first.size
            val existing = first.take(i % 3)
            val was = says { PasswordImportBefore.plan(csv, existing, 5) }
            assertEquals(was, says { PasswordImport.plan(csv, existing, 5) }, "file $i, the one in use")
            // Read by the site rule there was, a few files have other sites (SitesTest).
            if (!RustCore.sites) return@repeat
            assertEquals(was, says { core(csv, existing) }, "file $i")
            assertEquals(PasswordImportBefore.notIn(existing, first), importNotIn(existing, first).map { first[it.toInt()] }, "file $i")
        }
        assertTrue(planned > 5_000, "$planned")
    }

    @Test fun `repeated logins are put together alike`() {
        val random = Random(2)
        val notes = listOf("", "", "a", " a ", "b", "\"a\nb\"", "\" a \r\nb\n\"", "\"b\na\"", "\"a\n\nb\"", "ab")
        val codes = listOf("", "", "GEZDGNBVGY3TQOJQ", "gezd gnbv gy3t qojq", "KRSXG5CTMVRXEZLU", "otpauth://totp/B:me?secret=GEZDGNBVGY3TQOJQ&digits=8",
            "\"KRSXG5CTMVRXEZLU\nnot a key!\"", "a")
        var added = 0
        var other = 0
        fun file() = ("title,url,username,password,notes,otp\n" + List(1 + random.nextInt(6)) {
            "${listOf("T", "U").random(random)},${listOf("a.com", "").random(random)},me,${listOf("pw", "pw", "").random(random)},${notes.random(random)},${codes.random(random)}\n"
        }.joinToString("")).toByteArray()
        repeat(5_000) { i ->
            var existing = PasswordImportBefore.plan(file(), emptyList(), 5).entries.take(i % 4)
            if (i % 5 == 0) existing = existing.map { e -> e.copy(totp = e.totp?.copy(secret = "gezd gnbv gy3t qojq", digits = 9u, period = 0u)) }
            if (i % 7 == 0) existing = existing.map { e -> e.copy(totp = e.totp?.copy(piece = 1u)) }
            if (i % 3 == 0) existing = existing + existing.map { it.copy(notes = "b", totp = null) }
            val csv = file()
            val was = PasswordImportBefore.plan(csv, existing, 5)
            assertEquals(says { was }, says { core(csv, existing) }, "file $i")
            added += was.added
            other += was.other
            // Nothing of it is left to say once it is in the vault.
            val again = PasswordImportBefore.plan(csv, was.entries, 5)
            assertEquals(0, again.other, "file $i again")
        }
        assertTrue(added > 1_000 && other > 1_000, "$added $other")
    }

    @Test fun `logins with only a username or notes are exported, and read back`() {
        fun entry(user: String, notes: String) = PasswordImportBefore.newEntry("", user, "", notes, false, null, "", 5)
        val entries = listOf(entry("just a username", ""), entry("a username", "and,\n\"a note\""), entry("", "just a note"))
        val csv = loginsCsv(entries).toByteArray()
        for (plan in listOf<(List<Entry>) -> ImportPlan>({ PasswordImport.plan(csv, it, 5) }, { PasswordImportBefore.plan(csv, it, 5) })) {
            assertEquals(entries.map { it.copy(id = "") }, plan(emptyList()).entries.map { it.copy(id = "") })
            assertEquals(listOf(0, 3), plan(entries).let { listOf(it.count, it.duplicates) })
        }
    }

    @Test fun `a new login is the same, by the core and by the Kotlin`() {
        if (RustCore.sites) for (site in cells) for (user in cells) {
            val was = PasswordImportBefore.newEntry(site, user, " pw", "n ", site.length % 2 == 0, null, site, 5)
            val now = newLogin(site, user, " pw", "n ", site.length % 2 == 0, null, site, 5uL)
            assertEquals(was.copy(id = ""), now.copy(id = ""))
            assertEquals(32, now.id.length)
        }
        assertEquals(PasswordImport.MAX_BYTES, maxPasswordImport().toLong())
    }

    /** `-Dvulti.time=1`: an import of 1,000 and of 100,000 rows, planned and handed over to save; medians of 9. */
    @Test fun `what an import costs`() {
        if (System.getProperty("vulti.time") == null) return
        for (n in listOf(1_000, 100_000)) {
            val csv = ("Title,URL,Username,Password,Notes,OTPAuth\n" + (0 until n).joinToString("") {
                "Site $it,https://www.site$it.example/login,user$it@example.com,\"pw,$it\",,\n" }).toByteArray()
            fun ms(f: () -> Int): Double = List(9) { val t = System.nanoTime(); check(f() == n); (System.nanoTime() - t) / 1e6 }.sorted()[4]
            val kotlin = { PasswordImportBefore.notIn(emptyList(), PasswordImportBefore.plan(csv, emptyList(), 5).entries).size }
            val core = { planPasswordImport(csv, emptyList(), 5uL).toSave(emptyList()).size }
            ms(core); ms(kotlin)
            println("time import $n rows: core ${ms(core)} ms, Kotlin ${ms(kotlin)} ms")
        }
    }
}
