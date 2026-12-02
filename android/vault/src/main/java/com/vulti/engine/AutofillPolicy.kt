// Which site an autofill request is for (APP-UI.md "Open in app"). Plain
// Kotlin so the decision is tested on the JVM; the Android service only
// extracts the inputs from the AssistStructure.
//
// Rules:
// - Only browsers are served, identified by package name AND signing
//   certificate (checked by the app against res/raw/privileged_browsers.json:
//   any app can be installed under a browser's name where that browser is
//   not). A browser reports the page's domain in ViewNode.getWebDomain(); any
//   app can put a web domain into its own view structure, so a domain from a
//   non-browser is never trusted.
// - The site is the web domain of the first node that has one (the top
//   document; iframes come later in the tree), never text from the page.
// - https only, except localhost / 127.0.0.1 (development servers).
// - Native apps are not filled or saved in this version: mapping a package to
//   a site safely needs Digital Asset Links verification over the network.
package com.vulti.engine

object AutofillPolicy {
    /** Browsers whose web domain is trusted. */
    val browsers = setOf(
        "app.vanadium.browser",   // GrapheneOS Vanadium
        "com.android.chrome",
        "com.chrome.beta",
        "org.mozilla.firefox",
        "com.brave.browser",
    )

    /**
     * The site (hostname) to look up or save, or null to do nothing.
     * [domains] / [schemes] are the web domain and scheme of each node that
     * has one, in tree order (scheme may be null when the browser omits it).
     * [signedAsListed]: the package's signing certificate is the browser's own.
     */
    fun site(packageName: String?, signedAsListed: Boolean, domains: List<String>, schemes: List<String?>): String? {
        if (packageName == null || packageName !in browsers || !signedAsListed) return null
        val i = domains.indexOfFirst { it.isNotBlank() }
        if (i < 0) return null
        val host = siteToHost(domains[i]) ?: return null
        val scheme = schemes.getOrNull(i)?.lowercase()
        val local = host == "localhost" || host == "127.0.0.1"
        if (scheme != null && scheme != "https" && !(scheme == "http" && local)) return null
        return host
    }
}
