// Unit tests of the desktop core's pure and file-level pieces: the store on
// disk (atomic writes, owner-only modes, levelled times, cut-short writes,
// the automatic-sync files), password import, single instance, QR codes,
// settings.
package com.vulti.desktop.core

import com.vulti.desktop.platform.dev.SoftwareDeviceKey
import com.vulti.engine.ImportException
import com.vulti.engine.PasswordImport
import com.vulti.engine.Sites
import com.vulti.engine.Vaults
import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.isCodeTransfer
import uniffi.vulti_ffi.parseCodeTransfer
import uniffi.vulti_ffi.parseCodeExport
import uniffi.vulti_ffi.planCodeImport
import uniffi.vulti_ffi.CodePlacement
import uniffi.vulti_ffi.CodeSkipReason
import uniffi.vulti_ffi.VultiException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.io.path.name
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopStoreTest {
    private val dir: Path = Files.createTempDirectory("vs").resolve("store")
    private fun mode(p: Path) = PosixFilePermissions.toString(Files.getPosixFilePermissions(p))
    private val tag = "ab".repeat(16)
    private val blobId = "cd".repeat(32)

    @Test fun ownerOnlyAndWhole() {
        val s = DesktopStore(dir)
        s.createSlots(mapOf(tag to byteArrayOf(1), "ef".repeat(16) to byteArrayOf(2)))
        s.writeSlot(tag, byteArrayOf(9, 9))
        s.saveMain(byteArrayOf(3)); s.saveQuick(byteArrayOf(4)); s.addInbox(byteArrayOf(5)); s.writeBlob(blobId, byteArrayOf(6))
        assertTrue(s.readSlot(tag)!!.contentEquals(byteArrayOf(9, 9)))
        assertTrue(s.loadMain()!!.contentEquals(byteArrayOf(3)))
        assertEquals(1, s.inbox().size)
        assertTrue(s.hasBlob(blobId))
        if (Fs.posix) {
            Files.walk(dir).use { all ->
                all.forEach { p -> assertEquals(if (Files.isDirectory(p)) "rwx------" else "rw-------", mode(p), p.toString()) }
            }
        }
        // No temp files are left behind.
        Files.walk(dir).use { all -> assertTrue(all.noneMatch { it.name.endsWith(".tmp") }) }
        s.saveMain(null); assertNull(s.loadMain())
        s.deleteBlob(blobId); assertFalse(s.hasBlob(blobId))
        s.removeInbox(s.inbox().keys.single()); assertTrue(s.inbox().isEmpty())
        s.deleteAllSlots(); assertFalse(s.hasSlots())
    }

    @Test fun inboxMetaAndDoneList() {
        val s = DesktopStore(dir)
        val main = byteArrayOf(3, 1, 4)
        s.saveMain(main)
        val mark = com.vulti.engine.Vaults.inboxMark(main)
        s.addInbox(mark + byteArrayOf(1), null, com.vulti.engine.InboxMeta(blobId, false).toBytes())
        s.addInbox(mark + byteArrayOf(2), null, com.vulti.engine.InboxMeta("", true).toBytes())
        // The meta files are not items; a carried copy is not this device's save for the daily reminder.
        assertEquals(2, s.inbox().size)
        assertEquals(setOf(blobId, ""), s.inboxMeta().values.map { com.vulti.engine.InboxMeta.from(it)!!.blob }.toSet())
        assertEquals(1, DesktopStore.unsyncedSaves(dir).size)
        s.inbox().keys.forEach { s.removeInbox(it) }
        assertTrue(s.inbox().isEmpty() && s.inboxMeta().isEmpty())
        Files.list(dir.resolve("inbox")).use { assertEquals(0L, it.count()) }
        s.saveInboxDone("ab".repeat(16).toByteArray()); assertEquals("ab".repeat(16), String(s.loadInboxDone()!!))
        s.saveInboxDone(null); assertNull(s.loadInboxDone())
    }

    @Test fun refusesNamesThatAreNotIds() {
        val s = DesktopStore(dir)
        s.createSlots(mapOf(tag to byteArrayOf(1)))
        assertFailsWith<IllegalArgumentException> { s.readSlot("../main.vault") }
        assertFailsWith<IllegalArgumentException> { s.writeSlot("AB", byteArrayOf()) }
        assertFailsWith<IllegalArgumentException> { s.writeBlob("../../x", byteArrayOf()) }
        assertFailsWith<IllegalArgumentException> { s.removeInbox("../x") }
    }

    @Test fun cutShortWritesAreCleanedUp() {
        val s = DesktopStore(dir)
        s.createSlots(mapOf(tag to byteArrayOf(1)))
        // What a crash mid-write leaves: temp files beside the real ones, and a half-made slots folder.
        Files.write(dir.resolve("slots/.0123.tmp"), byteArrayOf(7))
        Files.write(dir.resolve(".main.tmp"), byteArrayOf(7))
        Files.createDirectories(dir.resolve("abcd.tmp")).also { Files.write(it.resolve(tag), byteArrayOf(1)) }
        val again = DesktopStore(dir)
        Files.walk(dir).use { all -> assertTrue(all.noneMatch { it.name.endsWith(".tmp") }) }
        assertTrue(again.readSlot(tag)!!.contentEquals(byteArrayOf(1)))
        assertEquals(listOf(tag), again.slotFiles().map { it.name })
    }

    @Test fun slotTimesAreLevelled() {
        val s = DesktopStore(dir)
        val tags = (0 until 6).map { "%032x".format(it) }
        s.createSlots(tags.associateWith { byteArrayOf(it.length.toByte()) })
        s.saveQuick(byteArrayOf(1))
        val old = FileTime.fromMillis(1_000_000)
        s.slotFiles().forEach { Fs.setTimes(it, old) }
        Thread.sleep(20)
        s.writeSlot(tags[2], byteArrayOf(8)) // a change to one vault's slot ...
        val times = s.slotFiles().map { Files.getLastModifiedTime(it) }.toSet() + Files.getLastModifiedTime(s.quickPath)
        assertEquals(1, times.size, "... leaves every slot and the quick store with one time")
        assertTrue(times.single() > old)
        assertEquals(6, s.slotFiles().size)
    }

    @Test fun activityBoxIsKeptAndLevelled() {
        val s = DesktopStore(dir)
        assertTrue(s.keepsActivity)
        assertNull(s.loadActivity())
        val tags = (0 until 6).map { "%032x".format(it) }
        s.createSlots(tags.associateWith { byteArrayOf(1) })
        s.saveActivity(byteArrayOf(7, 7))
        assertTrue(s.loadActivity()!!.contentEquals(byteArrayOf(7, 7)))
        val file = dir.resolve("activity.bin")
        if (Fs.posix) assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
        Fs.setTimes(file, FileTime.fromMillis(1_000_000))
        Thread.sleep(20)
        s.writeSlot(tags[1], byteArrayOf(2))
        // A slot write levels the activity box with the slots: its time does not tell which vault was unlocked.
        assertEquals(Files.getLastModifiedTime(s.slotFiles().first()), Files.getLastModifiedTime(file))
        s.saveActivity(null)
        assertFalse(Files.exists(file))
    }

    @Test fun automaticSyncFilesBesideTheMainVault() {
        val s = DesktopStore(dir)
        s.saveMainRoster(byteArrayOf(1)); s.saveDevicePackage(byteArrayOf(2)); s.saveWaitingShare(byteArrayOf(3))
        assertTrue(s.loadMainRoster()!!.contentEquals(byteArrayOf(1)))
        assertTrue(s.loadDevicePackage()!!.contentEquals(byteArrayOf(2)))
        assertTrue(s.loadWaitingShare()!!.contentEquals(byteArrayOf(3)))
        assertTrue(Files.isRegularFile(dir.resolve("main.roster")) && Files.isRegularFile(dir.resolve("device.bin")))
        assertTrue(Files.isRegularFile(dir.resolve("member/waiting.bin")), "a member's waiting package goes under member/")
        if (Fs.posix) listOf("main.roster", "device.bin", "member/waiting.bin").forEach {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.resolve(it))), it)
        }
        s.saveMainRoster(null); s.saveDevicePackage(null); s.saveWaitingShare(null)
        assertNull(s.loadMainRoster()); assertNull(s.loadDevicePackage()); assertNull(s.loadWaitingShare())
        assertFalse(Files.exists(dir.resolve("member/waiting.bin")))
    }

    @Test fun vaultsOnTheDesktopStore() {
        val key = SoftwareDeviceKey.ephemeral()
        val v = Vaults(DesktopStore(dir), key)
        v.ensureSlots()
        val n = DesktopStore(dir).slotFiles().size
        assertTrue(n in 5..11, "5 to 11 fillers")
        key.authorize(5_000)
        val at = v.locate("home")
        assertTrue(at.isEmpty)
        at.close()
        assertEquals(n, DesktopStore(dir).slotFiles().size, "looking writes nothing")
    }
}

class PasswordImportTest {
    @Test fun csv() {
        val p = PasswordImport.plan("﻿url,\"username\",password,notes\r\n\"a.com\",\"b,c\",\"d\"\"e\",\"line\nbreak\"\r\rb.com,x,\n\n".toByteArray(), emptyList())
        assertEquals(listOf(listOf("a.com", "b,c", "d\"e", "line\nbreak"), listOf("b.com", "x", "", "")),
            p.entries.map { listOf(it.host, it.username, it.password, it.notes) })
    }

    @Test fun plan() {
        val existing = listOf(PasswordImport.newEntry("dup.com", "me", "pw"))
        val csv = "name,url,username,password,note,otpauth\n" +
            "Dup,https://dup.com/,ME,pw,,\n" + // username case differs: same login
            "Bank,https://www.Bank.com:443/login, me ,  spaced  ,n,otpauth://totp/Bank:me?secret=JBSWY3DPEHPK3PXP&issuer=Bank\n" +
            "Bank again,https://www.bank.com, me , spaced ,,\n" +
            "Bank,https://www.bank.com,me,  spaced  ,,\n" + // repeated in the file
            "Router admin,,,,,\n" +
            "Server notes,,,,keep this,\n"
        val p = PasswordImport.plan(csv.toByteArray(), existing)
        // Like PasswordImport.swift: "Dup" is in the vault, the second "Bank" repeats the
        // first, and the two notes-only rows differ, so both are kept.
        assertEquals(1, p.duplicates)
        assertEquals(1, p.repeated)
        assertEquals(0, p.unusable, "a title alone becomes a note")
        val bank = p.entries.first { it.host == "bank.com" && it.password == "  spaced  " }
        assertEquals("me", bank.username)
        assertEquals("JBSWY3DPEHPK3PXP", bank.totp?.secret)
        assertTrue(bank.quick)
        val notes = p.entries.filter { it.host == "" }
        assertTrue(notes.none { it.quick })
        assertEquals(listOf("Router admin", "Server notes\nkeep this"), notes.map { it.notes })
    }

    @Test fun refusals() {
        assertEquals(ImportException.noColumns.message, assertFailsWith<ImportException> { PasswordImport.plan("a,b\n1,2".toByteArray(), emptyList()) }.message)
        assertEquals(ImportException.empty.message, assertFailsWith<ImportException> { PasswordImport.plan("url,password\n".toByteArray(), emptyList()) }.message)
        assertEquals(ImportException.notText.message, assertFailsWith<ImportException> { PasswordImport.plan(byteArrayOf(0xff.toByte(), 0xfe.toByte(), 0), emptyList()) }.message)
        val two = PasswordImport.plan("url,password\na.com,1\nb.com,2".toByteArray(), emptyList())
        // A subdomain is its root domain: the same login on login.dup.com is in the vault already,
        // and www.sub.com / app.sub.com in one file are one login.
        val sub = PasswordImport.plan("url,username,password\nhttps://login.dup.com/x,me,pw\nhttps://www.sub.com,a,1\nhttps://app.sub.com,a,1\nhttps://other.com,me,pw".toByteArray(), listOf(PasswordImport.newEntry("dup.com", "me", "pw")))
        assertEquals(1, sub.duplicates)
        assertEquals(1, sub.repeated)
        assertEquals(listOf("sub.com", "other.com"), sub.entries.map { it.host })
        val already: List<Entry> = listOf(two.entries[0])
        assertEquals(listOf("b.com"), PasswordImport.notIn(already, two.entries).map { it.host })
        assertEquals("bank.com", Sites.clean("HTTPS://user@Bank.com:8443/x?y#z"))
    }

    /** What the sheet lists, and what is saved from a plan that waited; once let go of, the core has none of it. */
    @Test fun whatAPlanHolds() {
        val csv = ("url,username,password\n" + (0 until 600).joinToString("") { "https://s$it.com,me,pw$it\n" }).toByteArray()
        val p = PasswordImport.plan(csv, emptyList())
        assertEquals(600, p.count)
        assertEquals(500, p.listed.size)
        assertEquals("s7.com" to "me", p.listed[7])
        val all = p.toSave(emptyList())
        assertEquals("pw599", all.last().password)
        assertEquals(all.drop(3), p.toSave(all.take(3)), "logins that reached the vault meanwhile")
        p.wipe()
        assertEquals(500, p.listed.size)
        if (com.vulti.engine.RustCore.imports) assertFailsWith<VultiException.NotFound> { p.toSave(emptyList()) }
    }

    @Test fun dashlane() {
        val csv = "username,username2,username3,title,password,note,url,category,otpUrl\n" +
            "alice,alice@alt.example,07000,Bank,pw,my note,https://bank.example,Finance,otpauth://totp/Bank:alice?secret=GEZDGNBVGY3TQOJQ\n"
        val p = PasswordImport.plan(csv.toByteArray(), emptyList())
        assertEquals(listOf("bank.example"), p.entries.map { it.host })
        assertEquals("alice", p.entries[0].username)
        assertEquals("my note\nalice@alt.example\n07000", p.entries[0].notes, "secondary logins fold into notes")
        assertEquals("GEZDGNBVGY3TQOJQ", p.entries[0].totp?.secret)
        // The older otpSecret column holds a bare secret.
        val secret = PasswordImport.plan("username,title,password,url,otpSecret\nbob,Mail,pw,https://mail.example,GEZDGNBVGY3TQOJQ\n".toByteArray(), emptyList())
        assertEquals("GEZDGNBVGY3TQOJQ", secret.entries[0].totp?.secret)
    }

    @Test fun roboform() {
        val csv = "Name,Url,MatchUrl,Login,Pwd,Note,Folder\nGitHub,https://github.com,,octo,s3cret,a note,/Work\n"
        val p = PasswordImport.plan(csv.toByteArray(), emptyList())
        assertEquals(listOf("github.com"), p.entries.map { it.host })
        assertEquals("octo", p.entries[0].username)
        assertEquals("s3cret", p.entries[0].password)
        assertEquals("a note", p.entries[0].notes)
    }

    @Test fun keeperHasNoHeader() {
        val csv = "Personal,Bank,alice,s3cret,https://bank.example,my note,,TFC:Keeper,otpauth://totp/Bank:alice?secret=GEZDGNBVGY3TQOJQ,Account Number,12345\n" +
            "Social,Example,bob,pw,https://example.com,,\n"
        val p = PasswordImport.plan(csv.toByteArray(), emptyList())
        assertEquals(listOf("bank.example", "example.com"), p.entries.map { it.host })
        assertEquals("alice", p.entries[0].username)
        assertEquals("s3cret", p.entries[0].password)
        assertEquals("GEZDGNBVGY3TQOJQ", p.entries[0].totp?.secret, "the code comes from TFC:Keeper")
        assertEquals("my note\nAccount Number: 12345", p.entries[0].notes, "a custom field is kept in notes")
        // A short headerless CSV is not mistaken for Keeper.
        assertFailsWith<ImportException> { PasswordImport.plan("a,b,c\n1,2,3\n".toByteArray(), emptyList()) }
    }

    /** Spaces at the ends of a password, a note or a custom field's value are part of it, in every layout. */
    @Test fun spacesAreKept() {
        val keeper = PasswordImport.plan(("Personal,Bank, alice ,  s3 cret\t ,https://bank.example,\"  my note\n\",,Door PIN,  12 34 \n" +
            "Social,Example,bob,\" \",https://example.com,,\n").toByteArray(), emptyList())
        assertEquals(listOf("  s3 cret\t ", " "), keeper.entries.map { it.password }, "Keeper")
        assertEquals("alice", keeper.entries[0].username, "a username is trimmed, as the form does")
        assertEquals("  my note\n\nDoor PIN:   12 34 ", keeper.entries[0].notes)
        for (header in listOf("Title,URL,Username,Password,Notes,OTPAuth", "name,url,username,password,note,x", "Name,Url,Login,Pwd,Note,Folder",
            "name,login_uri,login_username,login_password,notes,x", "title,website,username,password,notes,x")) {
            val p = PasswordImport.plan("$header\nBank,https://bank.example, me ,  pw ,\"  a note \",\n".toByteArray(), emptyList())
            assertEquals(listOf("me", "  pw ", "  a note "), p.entries.single().let { listOf(it.username, it.password, it.notes) }, header)
        }
        // A code's setup may have spaces round it and in it: they are not part of the secret, which the core keeps in one form.
        val code = PasswordImport.plan("url,username,password,totp\nhttps://a.example,me,pw,  gezd gnbv gy3t qojq  \n".toByteArray(), emptyList())
        assertEquals("GEZDGNBVGY3TQOJQ", code.entries.single().totp?.secret)
        // A code alone, kept by an earlier version as it was typed, is the same code.
        val alone = "url,username,password,totp\nhttps://a.example,me,,gezd gnbv gy3t qojq\n".toByteArray()
        val kept = PasswordImport.plan(alone, emptyList()).entries.single().let { it.copy(totp = it.totp!!.copy(secret = "gezd gnbv gy3t qojq")) }
        assertEquals(1 to 0, PasswordImport.plan(alone, listOf(kept)).let { it.duplicates to it.entries.size })
        // A note an earlier version imported without its outer spaces is the same note.
        val before = PasswordImport.newEntry("", "", "", "keep this")
        val again = PasswordImport.plan("url,username,password,notes\n,,,\" keep this\n\"\n".toByteArray(), listOf(before))
        assertEquals(1, again.duplicates)
        assertEquals(emptyList(), again.entries.map { it.notes })
    }

    /** Text is read and compared the same on every platform: the same cases as apple/Harness/ImportTest.swift. */
    @Test fun textRules() {
        fun plan(rows: String, header: String = "url,username,password,notes,otpauth", existing: List<uniffi.vulti_ffi.Entry> = emptyList()) =
            PasswordImport.plan("$header\n$rows".toByteArray(), existing)
        fun counts(p: com.vulti.engine.ImportPlan) = listOf(p.entries.size, p.duplicates, p.repeated, p.unusable)
        // Two passwords that only look the same are two passwords.
        val twoPasswords = "https://a.com,me,caf\u00E9,,\nhttps://a.com,me,cafe\u0301,,\n"
        assertEquals(listOf(2, 0, 0, 0), counts(plan(twoPasswords)))
        assertEquals(1, plan(twoPasswords, existing = listOf(plan(twoPasswords).entries[0])).entries.size)
        // A username but for capitals, a Greek final sigma too.
        assertEquals(listOf(1, 0, 1, 0), counts(plan("https://a.com,\u039D\u0399\u039A\u039F\u03A3,pw,,\nhttps://a.com,\u03BD\u03B9\u03BA\u03BF\u03C3,pw,,\n")))
        // A later row's other note and code are kept, a second code as its setup text; a login in the vault is left as it is.
        val twice = "a.com,me,pw,one,\na.com,me,pw,two,GEZDGNBVGY3TQOJQ\na.com,me,pw,one,KRSXG5CTMVRXEZLU\n"
        val put = plan(twice)
        assertEquals("one\ntwo\nKRSXG5CTMVRXEZLU" to "GEZDGNBVGY3TQOJQ", put.entries.single().let { it.notes to it.totp?.secret })
        assertEquals(listOf(2, 2, 0), listOf(put.repeated, put.added, put.other))
        val known = plan(twice, existing = listOf(PasswordImport.newEntry("a.com", "me", "pw", "one")))
        assertEquals(listOf(0, 3, 2), listOf(known.count, known.duplicates, known.other))
        // A username alone is something the user had.
        val alone = ",jo,,,\n,JO,,,\n, \u200B,,,\n"
        assertEquals(listOf(1, 0, 1, 1), counts(plan(alone)))
        assertEquals(listOf(0, 2, 0, 1), counts(plan(alone, existing = plan(alone).entries)))
        // Only line breaks go from a password's ends.
        for (kept in listOf("\u000B", "\u000C", "\u0085", "\u2028", "\u2029", "\u00A0", "\u200B", "\t"))
            assertEquals("${kept}pw$kept", plan("https://a.com,me,\"${kept}pw$kept\",,\n").entries.single().password)
        assertEquals("pw", plan("https://a.com,me,\"pw\r\n\",,\n").entries.single().password)
        // A column's name with anything invisible round it.
        for (name in listOf("\"password\n\"", "password\u200B", "\u00A0Password ", "\uFEFFpassword"))
            assertEquals("pw", plan("https://a.com,me,pw\n", "url,username,$name").entries.single().password, name)
        assertEquals("a.com", plan("https://a.com,me,pw\n", "\uFEFF\uFEFFurl,username,password").entries.single().host)
        // Lines of code setups end at line breaks only; a mark does not hide a "/".
        assertEquals(null, plan("https://a.com,me,pw,,\"GEZDGNBVGY3TQOJQ\u2028not a key!\"\n").entries.single().totp)
        assertEquals("a.com", plan("https://a.com/\u0301x,me,pw,,\n").entries.single().host)
        assertEquals("a.com:\u00BD", plan("https://a.com:\u00BD,me,pw,,\n").entries.single().host)
        // A leading "www." goes whatever follows it (the same cases as apple/Harness/ListTest.swift).
        for ((typed, site) in listOf("www.\u0301a.b" to "\u0301a.b", "https://WWW.\u200D.example/x" to "\u200D.example",
            "www.a.\u0301b" to "a.\u0301b", "www.\u0301com" to "www.\u0301com"))
            assertEquals(site, plan("$typed,me,pw,,\n").entries.single().host)
    }

    /** A site's address, IPv6 too: the port goes, the address stays (the same cases as apple/Harness/ListTest.swift). */
    @Test fun cleanKeepsAnIpv6Address() {
        for ((typed, site) in listOf("::1" to "::1", "http://[::1]:8080/x" to "[::1]", "[2001:db8::10]" to "[2001:db8::10]", "2001:DB8::10" to "2001:db8::10",
            "https://me@[fe80::1]:443" to "[fe80::1]", "10.0.0.1:8080" to "10.0.0.1", "a.com:80" to "a.com", "localhost:3000" to "localhost")) {
            assertEquals(site, com.vulti.engine.Sites.clean(typed), typed)
            assertEquals(site, com.vulti.engine.Sites.clean(site), "clean twice")
        }
        // The core reads both forms as one address.
        assertEquals(uniffi.vulti_ffi.normalizeHost("::1"), uniffi.vulti_ffi.normalizeHost("[::1]"))
    }

    /** A page stored by an earlier version may carry a session's token: not shown, and never an agent's. */
    @Test fun aStoredTokenStaysOut() {
        fun login(page: String?) = uniffi.vulti_ffi.Entry("p", "bank.example", "me", "pw", "", true, 1u, 1u, false, loginUrl = page)
        val token = login("https://login.bank.example/signin?session=S3CR3T&action=login#S3CR3T")
        assertEquals("https://login.bank.example/signin?action=login", com.vulti.engine.shownPage(token))
        assertEquals("https://login.bank.example/signin?action=login", AgentRotations.logins(listOf(token), 1_000).single().changeUrl)
        // Another site's page, or one that is no address: the login's own site.
        for (page in listOf("https://evil.example/S3CR3T", "javascript:S3CR3T", null))
            assertEquals("https://bank.example/", AgentRotations.logins(listOf(login(page)), 1_000).single().changeUrl, "$page")
    }

    /** No password in any row, for want of the column or of values: the plan says so. */
    @Test fun noPasswordsIsSaid() {
        fun said(s: String) = PasswordImport.plan(s.toByteArray(), emptyList()).noPasswords
        assertTrue(said("url,username,passwort\nhttps://a.com,me,pw\n"))
        assertTrue(said("url,username,password\nhttps://a.com,me,\nhttps://b.com,me,\n"))
        assertFalse(said("url,username,password\nhttps://a.com,me,\nhttps://b.com,me,pw\n"))
    }

    /** A row's own address is its login page (SPEC.md 6.20), the core's to clean; a site from the title has none. */
    @Test fun loginPage() {
        val p = PasswordImport.plan(("title,url,username,password\nBank,https://www.bank.example/login?next=1#top,me,pw\n" +
            "Mail,https://mail.example/,me,pw2\nshop.example,,me,pw3\nFtp,ftp://files.example/x,me,pw4\n").toByteArray(), emptyList())
        assertEquals(listOf("bank.example", "mail.example", "shop.example", "files.example"), p.entries.map { it.host })
        assertEquals(listOf("https://www.bank.example/login", null, null, null), p.entries.map { it.loginUrl })
    }
}

/** Codes from authenticator apps (decoding is shared Rust core, reached through the FFI). */
class CodeImportTest {
    @Test fun googleTransferCodes() {
        val uri = "otpauth-migration://offline?data=CjUKCkhlbGxvId6tvu8SF0dpdEh1YjpvY3RvQGV4YW1wbGUuY29tGgZHaXRIdWIgASgBMAI4AAopChQxMjM0NTY3ODkwMTIzNDU2Nzg5MBIHQmFuazpqbxoAIAIoAjACOAAKLQoOY291bnRlci1zZWNyZXQSCk9sZCBWUE46bWUaB09sZCBWUE4gASgBMAE4BxABGAIgACiSIQ%3D%3D"
        assertTrue(isCodeTransfer(uri) && !isCodeTransfer("otpauth://totp/x"))
        val c = parseCodeTransfer(uri)
        assertEquals(2, c.codes.size)
        assertEquals(2u, c.batchSize)
        assertEquals(4242u, c.batchId)
        assertEquals("GitHub", c.codes[0].issuer)
        assertEquals("JBSWY3DPEHPK3PXP", c.codes[0].secret)
        assertEquals(1, c.skipped.size)
        assertEquals(CodeSkipReason.COUNTER, c.skipped[0].reason)
    }

    @Test fun exportsAndPlacement() {
        val aegis = ("{\"version\":1,\"header\":{\"slots\":null,\"params\":null},\"db\":{\"version\":3,\"entries\":[" +
            "{\"type\":\"totp\",\"name\":\"octo@example.com\",\"issuer\":\"GitHub\",\"info\":{\"secret\":\"JBSWY3DPEHPK3PXP\",\"algo\":\"SHA1\",\"digits\":6,\"period\":30}}]}}").toByteArray()
        val codes = parseCodeExport(aegis).codes
        assertEquals("GitHub", codes.first().issuer)
        assertFailsWith<VultiException> { parseCodeExport("{\"services\":[],\"reference\":\"x\"}".toByteArray()) }
        val gh = PasswordImport.newEntry("github.com", "octo@example.com", "p")
        assertEquals(CodePlacement.Attach(gh.id), planCodeImport(listOf(gh), codes).first())
    }

    @Test fun gatherAndResolve() {
        val uri = "otpauth-migration://offline?data=CjUKCkhlbGxvId6tvu8SF0dpdEh1YjpvY3RvQGV4YW1wbGUuY29tGgZHaXRIdWIgASgBMAI4AAopChQxMjM0NTY3ODkwMTIzNDU2Nzg5MBIHQmFuazpqbxoAIAIoAjACOAAKLQoOY291bnRlci1zZWNyZXQSCk9sZCBWUE46bWUaB09sZCBWUE4gASgBMAE4BxABGAIgACiSIQ%3D%3D"
        var g = com.vulti.engine.CodeImport.scan(com.vulti.engine.CodeImport.Gathered(), uri)!!
        assertEquals(2, g.codes.size)
        // Scanning the same QR again adds nothing.
        g = com.vulti.engine.CodeImport.scan(g, uri)!!
        assertEquals(2, g.codes.size)
        assertTrue(g.batchIncomplete, "batch 1 of 2 is still waiting for the other QR")
        assertNull(com.vulti.engine.CodeImport.scan(g, "not a code"))

        val gh = PasswordImport.newEntry("github.com", "octo@example.com", "p")
        val actions = com.vulti.engine.CodeImport.resolve(listOf(gh), g.codes)
        assertEquals(listOf(gh.id), actions.attach.map { it.first.id }, "the GitHub code attaches to its login")
        assertEquals(1, actions.newLogins.size, "the Bank code becomes a new login")
        assertEquals("JBSWY3DPEHPK3PXP", actions.attach[0].second.secret)
    }
}

class SingleInstanceTest {
    @Test fun secondLaunchHandsOver() {
        val dir = Files.createTempDirectory("vi")
        val first = SingleInstance(dir)
        val got = CompletableFuture<List<String>>()
        first.onRaise = { got.complete(it) }
        assertTrue(first.acquire(emptyList()))
        if (Fs.posix) assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.resolve("app.port"))))
        val second = SingleInstance(dir)
        assertFalse(second.acquire(listOf("otpauth://totp/x?secret=JBSWY3DPEHPK3PXP")))
        assertEquals(listOf("otpauth://totp/x?secret=JBSWY3DPEHPK3PXP"), got.get(5, TimeUnit.SECONDS))
        // Without the token: no answer, no raise.
        val port = Files.readString(dir.resolve("app.port")).split(' ')[0].toInt()
        java.net.Socket("127.0.0.1", port).use { s ->
            s.getOutputStream().write("{\"token\":\"wrong\",\"args\":[]}\n".toByteArray())
            assertNull(s.getInputStream().bufferedReader().readLine())
        }
        first.close()
        // Once the first has gone, the next launch is the first again.
        val third = SingleInstance(dir)
        assertTrue(third.acquire(emptyList()))
        third.close()
    }
}

class QrAndPrefsTest {
    @Test fun qrRoundTrip() {
        val text = "VULTI1:" + "0123456789ABCDEF".repeat(12) + ":home"
        val m = QrCodes.matrix(text)
        // Drawn under the vulti.org link (the core reads either form).
        val drawn = "https://vulti.org/c#$text"
        assertEquals(drawn, QrCodes.decode(QrCodes.image(m, 4)))
        assertNull(QrCodes.decode(java.awt.image.BufferedImage(50, 50, java.awt.image.BufferedImage.TYPE_INT_RGB)))
        val f = Files.createTempFile("vq", ".png")
        javax.imageio.ImageIO.write(QrCodes.image(m), "png", f.toFile())
        assertEquals(drawn, QrCodes.decode(f))
        Files.writeString(f, "not a picture")
        assertNull(QrCodes.decode(f))
    }

    @Test fun prefs() {
        val file = Files.createTempDirectory("vp").resolve("settings.json")
        val p = Prefs(file)
        p.set("autoLock", 15); p.set("get", "1 2 3"); p.set("help.intro", true)
        val q = Prefs(file)
        assertEquals(15, q.int("autoLock", 5)); assertEquals("1 2 3", q.string("get")); assertTrue(q.bool("help.intro"))
        Files.writeString(file, "{broken")
        assertEquals(5, Prefs(file).int("autoLock", 5), "a broken file is ignored")
    }

    /** ZXing alone misses about 2 in 100 of these; decode must read every one. */
    @Test fun everyCodeReadsBack() {
        val r = java.util.Random(1)
        repeat(500) {
            val hex = (1..196).map { "0123456789ABCDEF"[r.nextInt(16)] }.joinToString("")
            val text = "VULTI1:$hex.686F6D65"
            assertEquals("https://vulti.org/c#$text", QrCodes.decode(QrCodes.image(QrCodes.matrix(text))), "code $it")
        }
    }
}
