// The site rule as it was written in Kotlin: what the engine answers with [RustCore.sites] off, and what the
// core's (`sites.rs`) is compared with (SitesTest). To go once the core's has shipped.
package com.vulti.engine

import uniffi.vulti_ffi.VultiException
import uniffi.vulti_ffi.normalizeHost

object SitesBefore {
    /** "https://www.Bank.com:443/login" -> "www.bank.com": the hostname only, not validated. */
    fun clean(input: String): String {
        var s = Sites.lower(Sites.trim(input))
        s.indexOf("://").takeIf { it >= 0 }?.let { s = s.substring(it + 3) }
        s.indexOfFirst { it in "/?#" }.takeIf { it >= 0 }?.let { s = s.substring(0, it) }
        s.lastIndexOf('@').takeIf { it >= 0 }?.let { s = s.substring(it + 1) }
        if (s.startsWith("[")) {
            // An IPv6 address with a port: the brackets hold the address.
            val end = s.indexOf(']')
            if (end >= 0 && s.length > end + 1 && s[end + 1] == ':' && s.substring(end + 2).all { it in '0'..'9' }) s = s.substring(0, end + 1)
        } else if (!(s.count { it == ':' } > 1 && s.all { it in '0'..'9' || it in 'a'..'f' || it == ':' || it == '.' })) { // not a bare IPv6 address
            val colon = s.lastIndexOf(':')
            if (colon >= 0 && s.substring(colon + 1).all { it in '0'..'9' }) s = s.substring(0, colon)
        }
        return s
    }

    /** "https://Login.Bank.com:443/x" -> "login.bank.com", or null if it is not a valid site. */
    fun siteToHost(input: String): String? {
        var s = input.trim()
        val scheme = s.indexOf("://")
        if (scheme >= 0) s = s.substring(scheme + 3)
        s = s.takeWhile { it != '/' && it != '?' && it != '#' }
        s = s.substringAfterLast('@')
        s = if (s.startsWith("[")) {
            s.substringBefore(']') + "]"
        } else if (s.count { it == ':' } == 1) {
            s.substringBefore(':')
        } else s
        s = s.lowercase().trimEnd('.')
        if (s.isEmpty()) return null
        return try { normalizeHost(s); s } catch (e: VultiException) { null }
    }

    fun sharedAddress(text: String): String? = text.split(Regex("\\s+"))
        .firstOrNull { (it.startsWith("https://", ignoreCase = true) || it.startsWith("http://", ignoreCase = true)) && siteToHost(it) != null }

    fun getQuery(input: String): String? {
        val t = input.trim()
        if (t.isNotEmpty() && t.none { it in ".:/@?#" }) return t.lowercase()
        return siteToHost(input)
    }

    fun withoutWww(host: String): String =
        if (host.startsWith("www.", ignoreCase = true) && host.substring(4).contains('.')) host.substring(4) else host

    private val roots = java.util.concurrent.ConcurrentHashMap<String, String>()

    /**
     * A stored site as the list names, sorts and groups it: its registrable
     * domain (the core's `normalizeHost`, by the public suffix list), so
     * "beta.foreflight.com" is "foreflight.com", under F, with the site's other
     * logins. Anything that is not a domain (an address, "localhost") is shown
     * without a leading "www.".
     */
    fun shownSite(host: String): String {
        if (host.isEmpty()) return host
        roots[host]?.let { return it }
        val root = try { normalizeHost(host) } catch (e: Exception) { withoutWww(host) }
        if (roots.size > 50_000) roots.clear()
        roots[host] = root
        return root
    }

    fun rootName(host: String): String {
        val r = Sites.fold(shownSite(host))
        if (r.contains(':') || r.split('.').all { p -> p.all { it.isDigit() } }) return r
        return r.substringBefore('.')
    }

    fun rootSiteKey(host: String): String = Sites.lower(shownSite(host))
}
