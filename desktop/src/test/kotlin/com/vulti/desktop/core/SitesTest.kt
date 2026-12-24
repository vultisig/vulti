package com.vulti.desktop.core

import com.vulti.engine.*
import uniffi.vulti_ffi.Entry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The engine's names for the core's site rule (`crates/vulti-core/tests/sites.rs` tests the rule). */
class SitesTest {
    @Test fun `the engine reads an address as the core does`() {
        assertEquals("login.bank.com", siteToHost("https://Login.Bank.com:443/x"))
        assertEquals("bank.com", siteToHost("bank.com?u=https://evil.com"))
        assertNull(siteToHost("https://evil.com\\@bank.com"))
        assertEquals("www.gov.uk", withoutWww("www.gov.uk"))
        assertEquals("bank.com", withoutWww("www.bank.com"))
        assertEquals("github", getQuery(" GitHub "))
        assertEquals("https://shop.example/x", sharedAddress("Shop https://shop.example/x"))
        assertEquals(listOf("bbc.co.uk", "bbc", "bbc.co.uk"), listOf(shownSite("login.bbc.co.uk"), rootName("login.bbc.co.uk"), rootSiteKey("login.bbc.co.uk")))
    }

    @Test fun `a login an earlier version stored with trailing dots is still its site's`() {
        assertNull(siteKey("bank.com.."))
        assertEquals("bank.com", loginSite("bank.com.."))
        assertEquals("bank.com", loginHost("bank.com.."))
        val e = Entry(id = "1", host = "bank.com..", username = "ann", password = "pw", notes = "", quick = true, createdAt = 1uL, updatedAt = 1uL, deleted = false)
        assertEquals(1, loginsFor(listOf(e), "www.bank.com", "ann").size)
    }

    /** The desktop's Edit and Save 2FA code from the browser ([browserLogins]). */
    @Test fun `a login stored with trailing dots is changed from its site's pages`() {
        val typed = listOf(Entry("1", "bank.com..", "me", "p", "", false, 1u, 1u, false))
        assertEquals(1, browserLogins(typed, "www.bank.com", "me").size)
        assertEquals(0, browserLogins(typed, "bank.com..", "me").size)
    }
}
