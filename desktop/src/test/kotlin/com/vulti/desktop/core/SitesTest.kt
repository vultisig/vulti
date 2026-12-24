package com.vulti.desktop.core

import com.vulti.engine.*
import uniffi.vulti_ffi.*
import java.io.File
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The site rule: the core's (`sites.rs`), which the engine answers with, beside the one that was written in Kotlin
 * ([SitesBefore]), whichever is in use. Both give the same site for every ordinary address; where they were made to
 * differ (docs/SPEC.md 6.7 "Addresses") both answers are here.
 */
class SitesTest {
    private fun alike(address: String) {
        assertEquals(SitesBefore.clean(address), siteClean(address), "clean $address")
        assertEquals(SitesBefore.siteToHost(address), siteTypedHost(address), "host $address")
        assertEquals(SitesBefore.siteToHost(address)?.let(::siteKey), siteLookup(address), "site $address")
        assertEquals(SitesBefore.getQuery(address), siteQuery(address), "query $address")
        assertEquals(SitesBefore.sharedAddress("Shop $address"), siteFromText("Shop $address"), "shared $address")
        val host = siteClean(address)
        assertEquals(SitesBefore.withoutWww(host), siteWithoutWww(host), "www $address")
        assertEquals(SitesBefore.withoutWww(host), siteToStore(address), "stored $address")
        assertEquals(siteKey(host), siteOfLogin(host), "stored site $address")
        assertEquals(SiteLabels(SitesBefore.shownSite(host), SitesBefore.rootName(host), SitesBefore.rootSiteKey(host)), siteLabels(host), "names $address")
    }

    @Test fun `ordinary addresses have one site, by the core and by the Kotlin`() {
        for (a in listOf(
            "", " ", "github", "GitHub", "tax return", "bank.com", "www.bank.com", "WWW.Bank.com", "https://www.Bank.com:443/login",
            "HTTPS://user@Login.Bank.com:8443/a?b", "https://me:pw@bank.com#x", "bank.com.", "login.bank.co.uk", "co.uk",
            "beta.foreflight.com", "localhost", "localhost:3000", "http://intranet/x", "10.0.0.1", "10.0.0.1:8080", "10.0.0.01", "0x7f.1",
            "163", "256.1.1.1", "::1", "[::1]", "http://[::1]:8080/x", "2001:DB8::10", "acme.okta.com", "okta.com", "www.okta.com",
            "s3.amazonaws.com", "a.s3.amazonaws.com", "me.github.io", "xn--bcher-kva.de", "bücher.de", "a_b.com", "-a.com", "not a site",
            "android://hash==@com.bank.app/", "https://a.com/\u0301x", "ΟΔΟΣ.gr", "\tbank.com\r\n", "www.com", "wwwbank.com",
        )) alike(a)
        // What a browser reports for the hosts of the core's own table.
        val table = Json.parseObject(File("../crates/vulti-core/tests/fixtures/hosts.json").readText())
        assertTrue(table.size > 100)
        for (host in table.values) if (host is String && !host.endsWith("..") && !host.startsWith("www.") && !host.startsWith(".")) alike("https://$host/")
    }

    @Test fun `random addresses have one site, by the core and by the Kotlin`() {
        val random = Random(1)
        val labels = listOf("login", "Bank", "acme", "a", "x1", "xn--bcher-kva", "my-shop", "10", "bücher", "a_b")
        val ends = listOf("com", "co.uk", "okta.com", "github.io", "de", "s3.amazonaws.com", "gov.au", "local", "zendesk.com", "app")
        val before = listOf("", "https://", "HTTP://", "https://me@", "https://me:p%40w@", "me@", " ", "ftp://")
        val after = listOf("", "/", "/login", ":443", ":8443/x?y=1", "?a=b@c", "#f", " ", "/a:b", ":")
        repeat(20_000) {
            val own = List(1 + random.nextInt(3)) { labels.random(random) }
            val end = ends.random(random)
            // Before a name that is a suffix itself "www." is kept now: below.
            val www = if (random.nextInt(4) == 0 && end in listOf("com", "co.uk", "de")) listOf("www") else emptyList()
            alike(before.random(random) + (www + own + end).joinToString(".") + after.random(random))
        }
    }

    @Test fun `where the core's rule was made to differ from the Kotlin`() {
        // The site by the core, then by the Kotlin there was.
        for ((address, now, was) in listOf(
            Triple("bank.com/login?next=https://evil.com/", "bank.com", "evil.com"), // a scheme only before the path
            Triple("https://evil.com\\@bank.com", null, "bank.com"), // a browser opens evil.com
            Triple("bank.com..", null, "bank.com"), // another host to a browser, as the next three are refused by it
            Triple("bank.com:abc", null, "bank.com"),
            Triple("[::1", null, "[::1]"),
            Triple("[::1]x", null, "[::1]"),
            Triple("\u212Aiosk.com", null, "kiosk.com"), // the Kelvin sign
            Triple("bank.com\uFEFF", "bank.com", null), // white space a spreadsheet leaves
        )) {
            assertEquals(now, siteTypedHost(address), address)
            assertEquals(was, SitesBefore.siteToHost(address), address)
        }
        for ((address, now, was) in listOf(
            Triple("https://www.gov.uk/x", "www.gov.uk", "gov.uk"), Triple("www.acme.okta.com", "www.acme.okta.com", "acme.okta.com"),
        )) {
            assertEquals(now, siteToStore(address))
            assertEquals(was, SitesBefore.withoutWww(SitesBefore.siteToHost(address)!!))
        }
        // Found by its name, as on the iPhone and the Mac.
        assertEquals("bank", siteLabels(".bank.com").name)
        assertEquals("", SitesBefore.rootName(".bank.com"))
        // The engine answers by the rule in use.
        assertEquals(if (RustCore.sites) "bank.com" else "evil.com", siteToHost("bank.com?u=https://evil.com"))
    }

    @Test fun `a login an earlier version stored with trailing dots is still its site's`() {
        assertEquals("bank.com", siteOfLogin("bank.com.."))
        assertEquals("bank.com", siteLabels("bank.com..").shown)
        assertNull(siteKey("bank.com.."))
        assertEquals("bank.com", loginHost("bank.com.."))
        val e = Entry(id = "1", host = "bank.com..", username = "ann", password = "pw", notes = "", quick = true, createdAt = 1uL, updatedAt = 1uL, deleted = false)
        assertEquals(if (RustCore.sites) 1 else 0, loginsFor(listOf(e), "www.bank.com", "ann").size)
    }

    /** The desktop's Edit and Save 2FA code from the browser ([browserLogins]). */
    @Test fun `a login stored with trailing dots is changed from its site's pages`() {
        if (!RustCore.sites) return
        val typed = listOf(uniffi.vulti_ffi.Entry("1", "bank.com..", "me", "p", "", false, 1u, 1u, false))
        assertEquals(1, browserLogins(typed, "www.bank.com", "me").size)
        assertEquals(0, browserLogins(typed, "bank.com..", "me").size)
    }

    /** `-Dvulti.time=1`: what one call costs, core and Kotlin; medians of 9 runs of 100,000. */
    @Test fun `what a call costs`() {
        if (System.getProperty("vulti.time") == null) return
        val host = "login.foreflight.com"
        val address = "https://www.Bank.com:443/login"
        var n = 0
        fun ns(f: () -> Int): Long = List(9) {
            val t = System.nanoTime()
            repeat(100_000) { n += f() }
            (System.nanoTime() - t) / 100_000
        }.sorted()[4]
        fun line(name: String, core: () -> Int, kotlin: () -> Int) { ns(core); ns(kotlin); println("time $name: core ${ns(core)} ns, Kotlin ${ns(kotlin)} ns") }
        line("clean", { siteClean(address).length }, { SitesBefore.clean(address).length })
        line("siteToHost", { siteTypedHost(address)!!.length }, { SitesBefore.siteToHost(address)!!.length })
        line("withoutWww", { siteWithoutWww("www.bank.com").length }, { SitesBefore.withoutWww("www.bank.com").length })
        line("getQuery", { siteQuery("GitHub")!!.length }, { SitesBefore.getQuery("GitHub")!!.length })
        line("loginSite", { siteOfLogin(host)!!.length }, { siteKey(host)!!.length })
        line("shown, name and key, first time", { siteLabels(host).key.length }, { val s = normalizeHost(host); Sites.lower(s).length + Sites.fold(s).length })
        line("shownSite, kept", { shownSite(host).length }, { SitesBefore.shownSite(host).length })
        line("rootName, kept", { rootName(host).length }, { SitesBefore.rootName(host).length })
        assertTrue(n != 0)
    }
}
