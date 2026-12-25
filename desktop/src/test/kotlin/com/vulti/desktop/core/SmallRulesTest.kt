package com.vulti.desktop.core

import com.vulti.engine.*
import uniffi.vulti_ffi.*
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The small rules the core has taken over, beside the Kotlin there was ("...Before"), whichever is in use. */
class SmallRulesTest {
    // limits
    @Test fun aLockedLookupIsRefusedAlike() {
        val r = Random(1)
        var s: GetLimit? = null
        var now = 100.0
        repeat(20_000) {
            now += listOf(0.0, 1.0, 119.5, 600.0, 5000.0, -300.0).random(r)
            val found = r.nextBoolean()
            assertEquals(GetThrottleBefore.turn(s, now), getTurn(s, now))
            assertEquals(GetThrottleBefore.used(s, now, found), getUsed(s, now, found))
            assertEquals(GetThrottleBefore.refused(s, now), getRefused(s, now))
            s = if (r.nextInt(5) == 0) getRefused(s, now) ?: s else getUsed(s, now, found)
        }
    }

    @Test fun aStoredNumberThatIsNoneLiftsNoLimit() {
        var kept = "NaN NaN 0.0"
        val t = GetThrottle({ kept }, { kept = it }, { 1.0 })
        repeat(5) { t.record(false) }
        if (RustCore.limits) assertEquals(600, t.waitSeconds())
        assertEquals(0u, GetThrottleBefore.turn(GetLimit(Double.NaN, Double.NaN, 0.0, null), 1.0).wait, "as it was: no limit")
    }

    // joins
    @Test fun aRunHasTheSameSteps() {
        val r = Random(2)
        fun ids() = (1..3).filter { r.nextBoolean() }.map { it.toByte() }.toByteArray()
        repeat(5_000) {
            val run = JoinRun(ids(), ids(), if (r.nextBoolean()) null else r.nextInt(1, 4).toUByte(), r.nextBoolean(), ids(),
                r.nextInt(2, 4).toUByte(), if (r.nextBoolean()) null else JoinParts(1u, 4u))
            assertEquals(JoinBefore.steps(run), joinSteps(run))
        }
    }

    @Test fun aSentNameIsCutBetweenCharacters() {
        for (n in listOf(" Mac\n", "", "  ", "Pixel 9", "x".repeat(70))) assertEquals(JoinBefore.clean(n), deviceName(n))
        val key = "a".repeat(63) + "\uD83D\uDD11" // its 64th character is two of Kotlin's
        assertEquals(key, deviceName(key))
        assertTrue(JoinBefore.clean(key)!!.last().isHighSurrogate(), "as it was: cut in half")
        assertEquals(mapOf(1 to "Mac"), JoinProgress.parse(mapOf("1" to " Mac ", "4" to "x", "2" to "", "3" to 5)))
    }

    // items
    @Test fun anItemIsCalledAndSavedAlike() {
        for (n in listOf("4111 1111 1111 4242", "12-34-56-78", "4111 42", "", "4111 1111 1111 4242\u00b2")) assertEquals(ItemsBefore.lastFour(n), cardLastFour(n))
        for (k in Items.kinds.map { it.kind } + "later") for (title in listOf("", "Visa", "Card", "Item")) {
            val item = Item(k, title, mapOf("type" to "API key", "ssid" to "Home"), "")
            assertEquals(ItemsBefore.title(item), itemName(item).let { if (it.word) say(it.text) else it.text })
            val keys = listOf("future", "photos") + (Items.kind(k)?.fields?.map { it.key } ?: emptyList())
            assertEquals(ItemsBefore.draft(k, " $title ", " Taxes / 2026/", keys), itemDraft(k, " $title ", " Taxes / 2026/", keys))
        }
    }

    // roster
    @Test fun aPinIsRefreshedAlike() {
        fun pin(ec: Int, pq: Int, size: Int = Pins.FULL_LEN) = ByteArray(size) { (if (it == 0) 4 else if (it < 65) ec else pq).toByte() }
        val pins = listOf(pin(1, 1), pin(1, 2), pin(2, 1), pin(3, 3), pin(1, 1, 65), pin(1, 1, 64), ByteArray(0), pin(1, 2).also { it[0] = 2 })
        for (a in pins) for (b in pins) {
            val before = when { a.contentEquals(b) -> OwnIdentityCheck.SAME; Pins.same(a, b) -> OwnIdentityCheck.PQ_CHANGED; else -> OwnIdentityCheck.KEY_CHANGED }
            assertEquals(before, checkOwnIdentity(a, listOf(b)))
            assertEquals(Pins.valid(b) && !a.contentEquals(b) && Pins.same(a, b), pinRefreshed(a, b))
        }
        val roster = mapOf(1.toUByte() to pin(1, 1), 3.toUByte() to pin(3, 3))
        assertTrue(pinToRefresh(roster, 1u, pin(1, 9)))
        assertFalse(pinToRefresh(roster, 1u, pin(3, 9)))
        assertFalse(pinToRefresh(roster, 2u, pin(1, 9)))
    }

    // codes
    @Test fun importedCodesArePlacedAlike() {
        fun code(issuer: String, account: String, secret: String = "JBSWY3DPEHPK3PXP") = Totp(secret, issuer, account, 6u, 30u, TotpAlgorithm.SHA1)
        val jo = PasswordImport.newEntry("github.com", "jo", "p")
        val al = PasswordImport.newEntry("github.com", "al", "p")
        val has = PasswordImport.newEntry("bank.com", "jo", "p").copy(totp = code("Bank", "jo", "GEZDGNBVGY3TQOJQ"))
        val entries = listOf(jo, al, has)
        val codes = listOf(code("GitHub", "jo"), code("GitHub", "", "MZXW6YTBOI"), code("Acme Bank", "x"), has.totp!!, code("login.x.com", ""))
        for (choice in listOf(emptyMap(), mapOf(1 to al.id), mapOf(1 to ""), mapOf(1 to "gone"), mapOf(1 to has.id), mapOf(2 to al.id))) {
            val now = codeImportActions(entries, codes, choice.mapKeys { it.key.toUInt() })
            assertEquals(CodeImportBefore.actions(entries, codes, choice), now)
            assertEquals(CodeAction.NewLogin("login.x.com"), now[4])
            if (2 !in choice) assertEquals(CodeAction.NewLogin(""), now[2])
        }
        // One code a login: jo's own first, wherever it stands, then those placed by hand.
        val three = listOf(code("GitHub", "", "MZXW6YTBOI"), code("GitHub", ""), code("GitHub", "jo", "KRSXG5CTMVRXEZLU"))
        for ((codes, choice, want) in listOf(
            Triple(three.take(2), mapOf(0 to jo.id, 1 to jo.id), listOf(jo.id, null)),
            Triple(three.take(2), mapOf(0 to jo.id, 1 to al.id), listOf(jo.id, al.id)),
            Triple(three, mapOf(0 to jo.id, 1 to al.id), listOf(null, al.id, jo.id)),
        )) {
            val placed = want.map { if (it == null) CodeAction.NewLogin("") else CodeAction.Attach(it) }
            assertEquals(placed, codeImportActions(entries, codes, choice.mapKeys { it.key.toUInt() }))
            assertEquals(placed, CodeImportBefore.actions(entries, codes, choice))
        }
        val again = listOf(code("github", "JO"), code("GitHub", "jo", "MZXW6YTBOI"), code("github", "jo", "mzxw6ytboi"))
        assertEquals(listOf(1u), codesNotHeld(codes, again))
        assertEquals(listOf(again[1]), CodeImportBefore.notHeld(codes, again))
        val link = "otpauth://totp/A:b?secret=JBSWY3DPEHPK3PXP"
        assertEquals(CodeImportBefore.read(link), readScannedCode(" $link\n"))
        for (t in listOf("hello", "otpauth://totp/x", "otpauth-migration://offline?data=%")) {
            assertNull(CodeImportBefore.read(t))
            assertTrue(runCatching { readScannedCode(t) }.exceptionOrNull() is CodeScanException)
        }
        assertEquals(listOf("github.com", ""), listOf(codeSite("GitHub", true), codeSite("GitHub", false)), "a site is guessed only for a form")
    }
}
