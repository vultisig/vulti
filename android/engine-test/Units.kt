// Checks of pure functions: password health, the list model, photos.
import com.vulti.engine.*
import com.vulti.engine.fileType // the app's, not the core's of the same name
import uniffi.vulti_ffi.*

/** The filter is offered for [v]. */
fun hasFiles(v: List<Entry>): Boolean = listView(PasskeyFolds.plain(v), shared = true).withFiles

/**
 * Password health (docs/APP-UI.md "Password health"): the core's analysis
 * through the bindings, and the breach check with an injected fetch (never
 * the network): only five-hex prefixes asked for, failures quiet, nothing
 * kept after clear (lock).
 */
fun healthTest() {
    val now = nowSeconds()
    val day = 86_400L
    val strong = generatePassword(defaultPasswordStyle())
    val code = totpFromSecret("JBSWY3DPEHPK3PXP", "code.example", "me")
    val reusedA = login("a.example", "me", "hT8@qL2!zR5w", at = now)
    val reusedB = login("b.example", "me", "hT8@qL2!zR5w", at = now - 400 * day)
    val weak = login("weak.example", "me", "Summer2024!", at = now - 10 * day)
    val fine = login("fine.example", "me", strong, at = now).copy(totp = code)
    val note = login("", "", "", at = now).copy(notes = "a note")
    val codeAlone = login("otp.example", "me", "", at = now).copy(totp = code)
    val entries = listOf(reusedA, reusedB, weak, fine, note, codeAlone)

    val r = passwordHealth(entries, now.toULong(), emptyMap())
    check(r.checked == 4u, "health: logins only, not a note or a code saved alone")
    check(r.logins.map { it.id }.toSet() == setOf(reusedA.id, reusedB.id, weak.id), "health: a generated password with a code has nothing wrong")
    check(r.reused == 2u && r.logins.first { it.id == reusedA.id }.reused == 2u, "health: reused, the same password on two logins")
    val w = r.logins.first { it.id == weak.id }.weak
    check(r.weak == 1u && w?.contains("guessing it takes") == true, "health: Summer2024! is weak ($w)")
    check(r.old == 1u && r.logins.first { it.id == reusedB.id }.old, "health: old after ${healthOldAfterDays()} days unchanged")
    check(r.noTotp == 3u && r.atRisk == 3u, "health: no one-time code on 3; a missing code alone is not at risk")
    check(changePasswordUrl("login.bank.com") == "https://login.bank.com/" && changePasswordUrl("") == null &&
        changePasswordUrl("evil.com/x") == null, "health: Change password on site opens https://<host>/ only")

    val prefixes = breachPrefixes(entries)
    check(prefixes.size == 3 && prefixes.all(BreachCheck::isPrefix), "breach check: one five-hex prefix per distinct password")
    val sha = java.security.MessageDigest.getInstance("SHA-1").digest(weak.password.toByteArray()).joinToString("") { "%02X".format(it) }
    val weakPrefix = sha.take(5)
    val strongPrefix = breachPrefixes(listOf(fine)).single()
    val asked = java.util.Collections.synchronizedList(mutableListOf<String>())
    var failing = setOf(strongPrefix)
    val fetch: (String) -> String = { p ->
        asked += p
        if (p in failing) throw java.io.IOException("offline")
        if (p == weakPrefix) "0018A45C4D1DEF81644B54AB7F969B88D65:0\r\n${sha.drop(5)}:1234\r\n" else "0000000000000000000000000000000000A:0\r\n"
    }
    val got = BreachCheck.ranges(prefixes + listOf("NOTHEX", "5BAA61"), fetch = fetch)
    check(asked.toSet() == prefixes.toSet() && asked.size == 3, "breach check: only the five-character prefixes are asked for, each once")
    check(strongPrefix !in got && got.size == 2, "breach check: a failed fetch is left out quietly")

    asked.clear()
    val h = Health(fetch = fetch, now = { now })
    check(h.report(entries).breached == 0u && asked.isEmpty(), "breach check: nothing is sent until it runs")
    check(h.check(entries) && h.report(entries).logins.first { it.id == weak.id }.breaches == 1234uL,
        "breach check: Summer2024! seen 1234 times, matched here by its suffix")
    check(h.incomplete, "breach check: a failed fetch leaves it incomplete, not an all-clear")
    asked.clear(); failing = emptySet()
    check(h.check(entries + login("new.example", "me", "x7#Kp9!vQ2\$m", at = now)) && asked.size == 2,
        "breach check: a change asks only for what is new, and again for what failed")
    check(!h.incomplete, "breach check: complete once every reply came")
    check(!h.check(entries) , "breach check: nothing more to ask for")
    failing = setOf(strongPrefix)
    val h2 = Health(fetch = fetch, now = { now })
    check(h2.check(entries) && h2.incomplete, "breach check: incomplete after a failure")
    failing = emptySet()
    check(h2.check(entries) && !h2.incomplete, "breach check: Try again that succeeds clears incomplete, and says so")
    failing = setOf(strongPrefix)
    val h3 = Health(fetch = fetch, now = { now })
    h3.check(entries); h3.clear()
    check(!h3.incomplete, "breach check: switching it off clears incomplete")
    h.clear()
    check(h.held == 0 && h.report(entries).breached == 0u, "breach check: at lock the replies are gone")
}

fun listTests() {
    val e = listOf(
        Entry("1", "b.com", "zed", "p", "", true, 30u, 50u, false),
        Entry("2", "A.com", "amy", "p", "", true, 20u, 60u, false),
        Entry("3", "c.org", "bob", "p", "", true, 10u, 40u, false),
        Entry("4", "b.com", "al", "p", "", true, 40u, 45u, false),
    )
    check(visibleEntries(e, "", Sort.NAME).map { it.id } == listOf("2", "4", "1", "3"), "Name sort: site then username, case-insensitive")
    check(visibleEntries(e, "", Sort.NEWEST).map { it.id } == listOf("4", "1", "2", "3"), "Newest sort: createdAt descending")
    check(visibleEntries(e, "", Sort.RECENT).map { it.id } == listOf("2", "1", "4", "3"), "Recently changed sort: updatedAt descending")
    check(visibleEntries(e, "B", Sort.NAME).map { it.id } == listOf("4", "1", "3"), "search matches site or username (b.com x2, bob)")
    check(visibleEntries(e, "  zz ", Sort.NAME).isEmpty(), "search with no match is empty")
    check(FileTree.subfolders("", setOf("TAXES", "Taxes", "taxes", "Ab", "aB")) == listOf("aB", "Ab", "taxes", "Taxes", "TAXES"),
        "folders alike but for case: a small letter first")
    check(siteToHost("https://Login.Bank.com:443/x?y") == "login.bank.com" && siteToHost("bank.com") == "bank.com" &&
        siteToHost("not a site") == null && siteToHost("") == null && siteToHost("user@shop.example") == "shop.example",
        "site field parsing (scheme, port, path, userinfo, invalid)")
    check(QuickTier.decoysFor(0) == 16 && QuickTier.decoysFor(12) == 4 && QuickTier.decoysFor(13) == 19, "decoy padding to multiples of 16, at least 4")
    check(AutofillPolicy.site("app.vanadium.browser", true, listOf("accounts.bank.com", "ads.example"), listOf("https", "https")) == "accounts.bank.com",
        "autofill: site is the browser's top web domain")
    check(AutofillPolicy.site("com.evil.app", true, listOf("bank.com"), listOf("https")) == null,
        "autofill: a web domain from a non-browser app is not trusted")
    check(AutofillPolicy.site("com.brave.browser", false, listOf("bank.com"), listOf("https")) == null,
        "autofill: a browser's package name with another signing certificate is not trusted")
    check(AutofillPolicy.site("com.android.chrome", true, listOf("bank.com"), listOf("http")) == null &&
        AutofillPolicy.site("com.android.chrome", true, listOf("localhost"), listOf("http")) == "localhost",
        "autofill: http only for localhost")
    check(AutofillPolicy.site("com.android.chrome", true, emptyList(), emptyList()) == null, "autofill: no web domain (native app view) -> nothing")
    check(AutofillPolicy.site("org.chromium.chrome", true, listOf("bank.com"), listOf("https")) == null &&
        AutofillPolicy.site("org.chromium.chrome", true, listOf("bank.com"), listOf("https"), AutofillPolicy.browsers + "org.chromium.chrome") == "bank.com",
        "autofill: Chromium only where a (debug) build adds it")
    check(AutofillPolicy.codeField("vcode vcode verification code", false) && AutofillPolicy.codeField("code enter the code", true) &&
        AutofillPolicy.codeField("mfa_input", false) && !AutofillPolicy.codeField("promo code", false),
        "autofill: a code field by its label or name; 'code' alone only on a short field")
    check(!AutofillPolicy.codeField("verify password", false) && !AutofillPolicy.codeField("backup code", true) &&
        !AutofillPolicy.codeField("footprint", false) && !AutofillPolicy.codeField("email", true),
        "autofill: a password, a backup code or a plain word is not a code field")
    check(AutofillPolicy.codeBoxes(listOf(-1, 1, 1, 1, 1, 1, 1)) == listOf(1, 2, 3, 4, 5, 6) && AutofillPolicy.codeBoxes(listOf(1, 1, -1)).isEmpty() &&
        AutofillPolicy.codeBoxes(List(9) { 1 }).isEmpty(), "autofill: a row of 4 to 8 one-character boxes is a code")
    check(AutofillPolicy.userField("login email") && AutofillPolicy.userField("j_username") && AutofillPolicy.userField("tel phone") &&
        !AutofillPolicy.userField("search q") && !AutofillPolicy.userField("hotel city"), "autofill: a username-first step's box by its words")
    appFillUnits()
    run {
        // Auto-lock (docs/APP-UI.md "Lock"): the same answers as apple/Harness/AutoLockTest.swift.
        val m = 60_000L
        fun due(idle: Long, flow: Boolean = false, ask: Boolean = false) = AutoLock.due(idle, flow, ask)
        check(!due(15 * m) && due(15 * m + 1), "auto-lock: after 15 idle minutes")
        check(!due(60 * m, flow = true) && !due(60 * m, flow = true, ask = true), "auto-lock waits for a pair, a share or a sync until it is over")
        check(!due(25 * m, ask = true) && due(25 * m + 1, ask = true), "auto-lock waits for an ask, at most 10 minutes more")
    }
    check(pendingTitle(1) == "1 saved login to review" && pendingTitle(2) == "2 saved logins to review", "pending banner text")

    // Files in the list.
    fun file(id: String, label: String, name: String, size: ULong, created: ULong, updated: ULong, mime: String = "") =
        Entry(id, "", "", "", "", false, created, updated, false, FileRef(label, name, mime, size, "0".repeat(64), "k"))
    val pass = file("f1", "Passport", "scan-2031.PDF", 1_234_567u, 25u, 55u)
    val tax = file("f2", "amazon invoice", "tax.txt", 512u, 5u, 70u)
    val m = e + pass + tax
    check(visibleEntries(m, "", Sort.NAME).map { it.id } == listOf("2", "f2", "4", "1", "3", "f1"),
        "Name sort with files: a file sorts by its label among the sites")
    check(visibleEntries(m, "", Sort.NEWEST).map { it.id } == listOf("4", "1", "f1", "2", "3", "f2") &&
        visibleEntries(m, "", Sort.RECENT).first().id == "f2", "Newest and Recently changed sort files with logins")
    check(visibleEntries(m, "", Sort.NAME, Kind.FILES).map { it.id } == listOf("f2", "f1") &&
        visibleEntries(m, "", Sort.NAME, Kind.PASSWORDS).map { it.id } == listOf("2", "4", "1", "3") &&
        visibleEntries(m, "", Sort.NAME, Kind.ALL).size == 6, "filter: Passwords, Files, All")
    run {
        val code = parseOtpauth("otpauth://totp/Shop:bob?secret=JBSWY3DPEHPK3PXP&issuer=Shop")
        val withCode = Entry("c1", "shop.example", "bob", "pw", "", true, 1u, 1u, false, totp = code)
        val codeOnly = Entry("c2", "auth.example", "", "", "", true, 1u, 1u, false, totp = code)
        val n = m + withCode + codeOnly
        check(visibleEntries(n, "", Sort.NAME, Kind.CODES).map { it.id } == listOf("c2", "c1") &&
            "c1" in visibleEntries(n, "", Sort.NAME, Kind.PASSWORDS).map { it.id } &&
            "c2" !in visibleEntries(n, "", Sort.NAME, Kind.PASSWORDS).map { it.id } &&
            hasFiles(listOf(codeOnly)),
            "filter 2FA: every entry with a code; a code alone is not under Passwords; a code alone offers the filter")
        // The same vault and the same answers as the Apple harness (apple/Harness/ListTest.swift, "2FA by kind").
        fun login(id: String, host: String, sf: uniffi.vulti_ffi.SecondFactor? = null, notes: String = "") =
            Entry(id, host, "zed", "p", notes, true, 1u, 1u, false, secondFactor = sf)
        val sms = login("t2", "a.net", uniffi.vulti_ffi.SecondFactor("sms", "+1 555 0100"), notes = "Gym locker")
        val sms2 = login("t3", "c.net", uniffi.vulti_ffi.SecondFactor("sms", "+15550100"))
        val mail = login("t4", "d.net", uniffi.vulti_ffi.SecondFactor("email", " Me@Mail.example"))
        val app = login("t5", "e.net", uniffi.vulti_ffi.SecondFactor("app", "Authy"))
        val none = login("t6", "f.net")
        val ways = listOf(withCode, sms, sms2, mail, app, none)
        fun ids(q: String, kind: Kind = Kind.ALL) = visibleEntries(ways, q, Sort.NAME, kind).map { it.id }.sorted()
        check(ids("", Kind.CODES) == listOf("c1", "t2", "t3", "t4", "t5"), "filter 2FA: a code, or another second factor (${ids("", Kind.CODES)})")
        check(!hasFiles(listOf(app, none)) && hasFiles(listOf(app, withCode)) && !hasFiles(listOf(withCode.copy(retiredAt = 5u))),
            "the filter is offered for a file, a code or an item; a retired login's code does not")
        check(ids("555-0100") == listOf("t2", "t3") && ids("me@mail") == listOf("t4") && ids("authy") == listOf("t5") && ids("501") == listOf("t3"),
            "search finds a 2FA address, or a number however it is spaced")
        check(ids("gym").isEmpty(), "search leaves a login's notes out")
        val noted = pass.copy(notes = "renew in May")
        check(visibleEntries(listOf(noted), "renew", Sort.NAME).isEmpty(), "search matches a file by its label and name, not its notes")
    }
    run {
        // Which entries the Passwords side lists: files and notes only in the shared segment, and notes in a search.
        val note = Entry("n1", "", "", "", "text", false, 1u, 1u, false, item = Item("note", "Plan", emptyMap(), ""))
        val some = e + pass + note
        val folds = PasskeyFolds.plain(some)
        check(listView(folds).visible.map { it.id }.sorted() == listOf("1", "2", "3", "4") &&
            listView(folds, "plan").visible.map { it.id } == listOf("n1") &&
            listView(folds, only = some.map { it.id }.toSet(), shared = true).visible.size == some.size,
            "the shared segment lists files and notes too; elsewhere they are on the Files side, and a search finds notes")
        val gone = e[0].copy(retiredAt = 9u)
        val two = PasskeyFolds.plain(listOf(gone, e[1], Entry("w", "", "", "", "", false, 1u, 1u, false, item = Item("wifi", "Home", emptyMap(), ""))))
        check(listView(two, only = setOf("1")).kindCounts[Kind.PASSWORDS] == 1 && listView(two).kindCounts[Kind.PASSWORDS] == 1 &&
            visibleEntries(listOf(gone, e[1]), "", Sort.NAME, Kind.PASSWORDS, setOf("1")).size == 1,
            "a filter's count is the number of rows it shows, in the decoy segment too")
    }
    check(visibleEntries(m, "scan", Sort.NAME).map { it.id } == listOf("f1") && visibleEntries(m, "PASS", Sort.NAME).map { it.id } == listOf("f1") &&
        visibleEntries(m, "a.com", Sort.NAME).map { it.id } == listOf("2") && visibleEntries(m, "tax", Sort.NAME, Kind.PASSWORDS).isEmpty(),
        "search matches a file's label or file name, a login's site or username")
    check(hasFiles(m) && !hasFiles(e), "the filter is offered only when the vault holds a file")
    val inDecoy = setOf("2", "1", "f1")
    check(visibleEntries(m, "", Sort.NAME, Kind.ALL, inDecoy).map { it.id } == listOf("2", "1", "f1") &&
        visibleEntries(m, "b.com", Sort.NAME, Kind.PASSWORDS, inDecoy).map { it.id } == listOf("1") &&
        visibleEntries(m, "", Sort.NEWEST, Kind.ALL, emptySet()).isEmpty() && visibleEntries(m, "", Sort.NAME, Kind.ALL, null).size == 6,
        "decoy pill: the decoy segment shows only what is in the decoy; search, sort and kind apply within it")
    check(fileLine(pass.file!!) == "PDF · 1.2 MB" && fileLine(tax.file!!) == "TXT · 512 B" &&
        fileType("README") == "FILE" && fileType(".bashrc") == "FILE" && fileSize(340_400) == "340 KB" && fileSize(999) == "999 B" && fileSize(16_777_216) == "16.8 MB",
        "row: type from the extension in capitals (FILE without one) and the size")
    check(defaultLabel("passport.pdf") == "passport" && defaultLabel("archive.tar.gz") == "archive.tar" && defaultLabel("README") == "README",
        "Add form: the label starts as the file name without its extension")
    check(previewOf(pass.file!!) == Preview.PDF && previewOf(tax.file!!) == Preview.TEXT &&
        previewOf(file("f3", "x", "photo.JPG", 1u, 1u, 1u).file!!) == Preview.IMAGE &&
        previewOf(file("f4", "x", "book.docx", 1u, 1u, 1u).file!!) == Preview.NONE &&
        previewOf(file("f5", "x", "picture", 1u, 1u, 1u, "image/png").file!!) == Preview.IMAGE,
        "Open: images, text and PDF have a preview; anything else has none")

    // Sort Username: one group a username whatever its case or spaces, A to Z, No username last.
    run {
        fun u(id: String, host: String, user: String) = Entry(id, host, user, "p", "", true, 1u, 1u, false)
        val g = usernameGroups(listOf(u("a", "z.com", "Me@Mail.example"), u("n", "b.com", ""), u("c", "c.com", "0400 111 222"), u("b", "a.com", " me@mail.example")))
        check(g.map { it.name } == listOf("0400 111 222", "me@mail.example", NO_USERNAME) && g[1].entries.map { it.id } == listOf("b", "a"),
            "sort Username: A to Z, one group whatever the case, Name order inside, No username last")
    }

    // Sort Label: the labels in menu order, No label last, Name order inside, no empty group.
    run {
        fun l(id: String, host: String, user: String, label: String) = Entry(id, host, user, "p", "", true, 1u, 1u, false, label = label)
        val bank = l("b", "bank.com", "me", "finance")
        val amex = l("x", "amex.com", "me", "finance")
        val jira = l("j", "jira.com", "me", "work")
        val shop = l("s", "shop.com", "me", "")
        val odd = l("o", "odd.com", "me", "Someday")
        val odd2 = l("o2", "odd2.com", "me", "someday")
        val boat = l("bo", "boat.com", "me", "Boat")
        val misc = l("m", "misc.com", "me", "other")
        val trip = l("t", "air.com", "me", "travel")
        val g = labelGroups(listOf(bank, jira, shop, pass, odd, misc, amex, odd2, trip, boat))
        check(g.map { it.label } == listOf("finance", "work", "travel", "Boat", "Someday", "other", "") &&
            g.map { it.name } == listOf("Finance", "Work", "Travel", "Boat", "Someday", "Other", "No label") &&
            g[0].entries.map { it.id } == listOf("x", "b") && g[4].entries.size == 2 && g[6].entries.map { it.id } == listOf("f1", "s"),
            "sort Label: menu order, own labels A to Z before Other (one group whatever the case), No label last (a file too), Name order inside, empty groups left out")
        check(visibleEntries(listOf(bank, jira, shop, amex), "", Sort.LABEL).map { it.id } == listOf("x", "b", "j", "s") &&
            visibleEntries(listOf(bank, jira, amex), "jira", Sort.LABEL).map { it.id } == listOf("j") && labelGroups(emptyList()).isEmpty(),
            "sort Label: the list in group order; search applies first")
        // Which labels are one is the core's to say: the same cases as apple/Harness/ListTest.swift.
        fun groups(vararg labels: String): List<List<String>> {
            val rows = labels.mapIndexed { i, s -> l("$i", "s$i.com", "me", s) }
            check(visibleEntries(rows, "", Sort.LABEL).size == rows.size, "sort Label: every login is in the list (${labels.joinToString()})")
            return labelGroups(rows).map { g -> listOf(g.label) + g.entries.map { it.id } }
        }
        check(groups("\u0130x", "i\u0307x") == listOf(listOf("\u0130x", "0", "1")), "labels: one the core joins and this platform would not")
        check(groups("\u03BF\u03B4\u03BF\u03C2", "\u039F\u0394\u039F\u03A3") == listOf(listOf("\u03BF\u03B4\u03BF\u03C2", "0", "1")), "labels: Greek capitals are the same label")
        check(groups("\u0131", "i").size == 2, "labels: a dotless i is another label")
        check(groups("caf\u00E9", "cafe\u0301").size == 2, "labels: two that only look the same are two, as in the core")
    }
    run {
        // A Greek word in capitals is found in small letters and the other way round, by its last letter too.
        val note = Entry("n", "", "", "", "", false, 1u, 1u, false, item = Item("note", "\u039F\u0394\u039F\u03A3", emptyMap(), ""))
        check(listOf("\u039F\u0394\u039F\u03A3", "\u03BF\u03B4\u03BF\u03C2", "\u03BF\u03B4\u03BF\u03C3").all { visibleEntries(listOf(note), it, Sort.NAME).size == 1 },
            "search: Greek capitals, final sigma or not")
        check(visibleEntries(e, " \n", Sort.NAME).size == e.size, "search: only white space is no search")
        // Sort Name asks for each title once: 5,000 items in well under the 135 ms and more it took before.
        val many = (0 until 5_000).map { i -> Entry("i$i", "", "", "", "", false, 1u, 1u, false, item = Item("wifi", "", mapOf("ssid" to "net ${i * 7919 % 5000}"), "")) }
        repeat(3) { visibleEntries(many, "", Sort.NAME) }
        val ms = (0 until 5).minOf { val t = System.nanoTime(); visibleEntries(many, "", Sort.NAME); (System.nanoTime() - t) / 1_000_000 }
        println("      sort Name of 5,000 items: $ms ms")
        check(listOf(0L, 999L, 1000L, 999_499L, 999_500L, 1_250_000L, 1_249_999L, 9_960_000L).map(::fileSize) ==
            listOf("0 B", "999 B", "1 KB", "999 KB", "1.0 MB", "1.3 MB", "1.2 MB", "10.0 MB"), "file sizes, halves up")
    }
}

// ---------------------------------------------------------------- photos

/** One JPEG segment: marker, length, body. */
fun segment(marker: Int, body: ByteArray): ByteArray {
    val len = body.size + 2
    return byteArrayOf(0xFF.toByte(), marker.toByte(), (len shr 8).toByte(), len.toByte()) + body
}

/** A little-endian TIFF (EXIF) with a camera make and a GPS latitude, as a phone writes it. */
fun exifWithGps(): ByteArray {
    val b = java.nio.ByteBuffer.allocate(104).order(java.nio.ByteOrder.LITTLE_ENDIAN)
    b.put("II".toByteArray()); b.putShort(42); b.putInt(8)
    // IFD0 at 8: Make, GPSInfo.
    b.putShort(2)
    b.putShort(0x010F); b.putShort(2); b.putInt(12); b.putInt(68)
    b.putShort(0x8825.toShort()); b.putShort(4); b.putInt(1); b.putInt(38)
    b.putInt(0)
    // GPS IFD at 38: GPSLatitudeRef "N", GPSLatitude 51/1 30/1 2/1.
    b.putShort(2)
    b.putShort(1); b.putShort(2); b.putInt(2); b.put("N".toByteArray()); b.put(0); b.putShort(0)
    b.putShort(2); b.putShort(5); b.putInt(3); b.putInt(80)
    b.putInt(0)
    b.put("TestMakeCam".toByteArray()); b.put(0)
    for (v in listOf(51, 30, 2)) { b.putInt(v); b.putInt(1) }
    return "Exif\u0000\u0000".toByteArray(Charsets.ISO_8859_1) + b.array()
}

/**
 * Photos (APP-UI.md "Photos"): PhotoClean.strip, the step every photo goes
 * through last before it is sealed, fed a photo with GPS EXIF. The app's
 * decode and re-encode (PhotoPrep, android.graphics) cannot run here.
 */
fun photoTests() {
    // A plain JPEG (JFIF only), then the same with EXIF + GPS, XMP, IPTC, MPF, an ICC profile and a comment.
    val img = java.awt.image.BufferedImage(64, 48, java.awt.image.BufferedImage.TYPE_INT_RGB)
    img.createGraphics().apply { color = java.awt.Color.RED; fillRect(0, 0, 32, 48); color = java.awt.Color.BLUE; fillRect(32, 0, 32, 48); dispose() }
    val plainOut = java.io.ByteArrayOutputStream()
    javax.imageio.ImageIO.write(img, "jpg", plainOut)
    val plain = plainOut.toByteArray()
    check(PhotoClean.metadata(plain).isEmpty(), "photo: a re-encoded JPEG has no metadata segment")
    // Inserted after SOI and APP0, where a camera puts them.
    val app0End = 2 + 2 + (((plain[4].toInt() and 0xFF) shl 8) or (plain[5].toInt() and 0xFF))
    val icc = segment(0xE2, "ICC_PROFILE\u0000\u0001\u0001profile".toByteArray(Charsets.ISO_8859_1))
    val tagged = plain.copyOfRange(0, app0End) +
        segment(0xE1, exifWithGps()) +
        segment(0xE1, "http://ns.adobe.com/xap/1.0/\u0000<x:xmpmeta><exif:GPSLatitude>51,30N</exif:GPSLatitude></x:xmpmeta>".toByteArray(Charsets.ISO_8859_1)) +
        segment(0xED, "Photoshop 3.0\u0000IPTC city TestCity".toByteArray(Charsets.ISO_8859_1)) +
        segment(0xE2, "MPF\u0000second picture".toByteArray(Charsets.ISO_8859_1)) +
        icc +
        segment(0xFE, "secret comment".toByteArray()) +
        plain.copyOfRange(app0End, plain.size)
    val found = PhotoClean.metadata(tagged)
    check(found.any { it.startsWith("APP1 Exif") } && found.any { it.startsWith("APP1 http") } && "COM" in found &&
        javax.imageio.ImageIO.read(java.io.ByteArrayInputStream(tagged)) != null,
        "photo: the test photo carries EXIF with GPS, XMP, IPTC and a comment and still decodes: $found")
    val clean = PhotoClean.strip(tagged)
    val text = String(clean, Charsets.ISO_8859_1)
    check(PhotoClean.metadata(clean).isEmpty(), "photo: after strip no metadata segment is left")
    check(listOf("Exif", "TestMakeCam", "xmpmeta", "GPS", "TestCity", "secret comment", "MPF").none { it in text },
        "photo: no trace of the location, camera, XMP, IPTC or comment in the bytes")
    check("ICC_PROFILE" in text, "photo: the colour profile is kept")
    val decoded = javax.imageio.ImageIO.read(java.io.ByteArrayInputStream(clean))
    check(decoded != null && decoded.width == 64 && decoded.height == 48, "photo: the stripped photo decodes at the same size")
    check(clean.contentEquals(plain.copyOfRange(0, app0End) + icc + plain.copyOfRange(app0End, plain.size)),
        "photo: the image data is kept byte for byte")
    check(PhotoClean.strip(clean).contentEquals(clean), "photo: stripping twice changes nothing")
    check(runCatching { PhotoClean.strip("not a photo".toByteArray()) }.isFailure &&
        runCatching { PhotoClean.strip(tagged.copyOfRange(0, 30)) }.isFailure,
        "photo: something that is not a whole JPEG is refused")
    check(PhotoClean.targetSide(6000, 3000) == 4096 && PhotoClean.targetSide(4032, 3024) == 4032 && PhotoClean.targetSide(300, 4500) == 4096,
        "photo: very large photos are scaled to 4096 px on the longest side; a 12 MP photo keeps its size")
    check(PhotoClean.name(0, 0).startsWith("Photo ") && PhotoClean.name(0, 0).endsWith(".jpg") && PhotoClean.name(0, 2).endsWith("-3.jpg") &&
        previewOf(FileRef("x", PhotoClean.name(0), PhotoClean.MIME, 1u, "0".repeat(64), "k")) == Preview.IMAGE,
        "photo: named \"Photo <date time>.jpg\" (\"-2\", \"-3\" for later ones of a pick) and shown as an image")
}

/**
 * Raw sealed frames (docs/APP-PROTOCOL.md "Raw sealed frames"): what a frame
 * seals, and two connected ends, one that reads them and one from before.
 */
fun rawFrameTests() {
    val piece = ByteArray(1000) { (it % 251).toByte() }
    val back = RawFrames.parse(RawFrames.plain(mapOf("t" to "blob", "seq" to 3, "data" to piece, "small" to byteArrayOf(1, 2))))
    check(back.type == "blob" && back.bytes("data").contentEquals(piece) && back.bytes("small").contentEquals(byteArrayOf(1, 2)) &&
        back.int("seq") == 3 && !back.containsKey(RawFrames.ATTACHED), "raw frames: the bytes go beside the JSON")
    check(RawFrames.parse(RawFrames.plain(mapOf("t" to "ping"))).type == "ping", "raw frames: a message with no bytes")
    check(runCatching { RawFrames.parse(byteArrayOf(0, 0, 0, 9, 0x7b, 0x7d)) }.exceptionOrNull() is ProtocolException,
        "raw frames: one shorter than it says is rejected")
    val named = Json.write(mapOf("t" to "x", RawFrames.ATTACHED to "t")).toByteArray()
    check(runCatching { RawFrames.parse(byteArrayOf(0, 0, 0, named.size.toByte()) + named) }.exceptionOrNull() is ProtocolException,
        "raw frames: an attachment cannot replace a field")
    check(RawFrames.json(mapOf("t" to "blob", "data" to piece))["data"] == B64.encode(piece), "raw frames: the JSON form carries bytes as base64")

    // Packed summaries and deltas: bytes for hex on the wire, the JSON form again on arrival.
    val ids = (1..3).map { "%02x".format(it).repeat(32) }
    val summary = Json.write(mapOf("records" to listOf(ids[0], ids[1]), "retired" to listOf(ids[2]))).toByteArray()
    val sent = RawFrames.packed(mapOf("t" to "summary", "summary" to summary))
    val onWire = sent.bytes("summary")
    check(onWire[0] == 0xb1.toByte() && onWire.size == 1 + 4 + 64 + 4 + 32, "packed: a summary is its ids as bytes (${onWire.size})")
    val came = Json.parseObject(String(RawFrames.unpacked(RawFrames.parse(RawFrames.plain(sent))).bytes("summary")))
    check(came["records"] == listOf(ids[0], ids[1]) && came["retired"] == listOf(ids[2]), "packed: and arrives as the summary it was")
    val delta = Json.write(mapOf("records" to listOf("0a0b0c"), "retired" to mapOf(ids[0] to "b:" + ids[1]),
        "batches" to mapOf(ids[1] to mapOf("ids" to listOf(ids[0]), "ec" to "01", "pq" to "0203")))).toByteArray()
    val sentDelta = RawFrames.packed(mapOf("t" to "delta", "delta" to delta)).bytes("delta")
    val cameDelta = Json.parseObject(String(RawFrames.unpacked(mapOf("t" to "delta", "delta" to sentDelta)).bytes("delta")))
    check(sentDelta[0] == 0xb2.toByte() && sentDelta.size < delta.size / 2 && cameDelta == Json.parseObject(String(delta)),
        "packed: a delta arrives as the delta it was")
    val odd = Json.write(mapOf("records" to listOf("xyz"), "retired" to emptyList<String>())).toByteArray()
    check(RawFrames.packed(mapOf("t" to "summary", "summary" to odd)).bytes("summary").contentEquals(odd), "packed: what cannot be packed goes as it is")
    check(runCatching { RawFrames.unpacked(mapOf("t" to "summary", "summary" to byteArrayOf(0xb1.toByte(), 0, 0))) }.exceptionOrNull() is ProtocolException,
        "packed: a malformed one is refused")
    check(RawFrames.unpacked(mapOf("t" to "summary", "summary" to summary)).bytes("summary").contentEquals(summary), "packed: the JSON form is left as it came")

    // Over a socket: the header's mark, and a JSON frame still read beside it.
    val server = java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())
    val a = FrameConnection.connect(java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), server.localPort))
    val b = FrameConnection(server.accept())
    try {
        a.sendRaw(piece)
        a.send(mapOf("t" to "ping"))
        val raw = b.receive()
        check(raw.type == "s" && (raw["c"] as? ByteArray)?.contentEquals(piece) == true, "raw frames: a raw frame arrives as its ciphertext")
        check(b.receive().type == "ping", "raw frames: a JSON frame after a raw one")
        check(!b.peerReadsRaw, "raw frames: none are sent to a peer that did not say it reads them")
        b.sendFinish(mapOf("t" to "hello", RawFrames.KEY to 1), byteArrayOf(7))
        val finish = a.receive()
        check(b.peerReadsRaw && RawFrames.reads(finish) && finish.bytes("finish").contentEquals(byteArrayOf(7)),
            "raw frames: hello and finish each say this side reads them")
        check(!b.peerPacks && RawFrames.readsPacked(finish), "packed: a hello that reads raw frames only is sent nothing packed")
        b.sendFinish(mapOf("t" to "hello", RawFrames.KEY to 1, RawFrames.PACK to 1), byteArrayOf(7))
        a.noteFinish(a.receive())
        check(b.peerPacks && a.peerPacks && a.peerReadsRaw, "packed: hello and finish each say this side reads them")
        b.sendFinish(mapOf("t" to "hello"), byteArrayOf(7))
        check(!b.peerReadsRaw && a.receive().type == "finish", "raw frames: a hello from before gets the JSON form")
    } finally {
        a.close(); b.close(); server.close()
    }
}
