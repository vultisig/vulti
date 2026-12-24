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
// - Any other app is served as an app ([appPage], AppLinks.kt): the site's own
//   Digital Asset Links file, or the user, says which site's logins it may have.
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
     * [trusted]: the browsers served; a debug build adds its test browser.
     */
    fun site(packageName: String?, signedAsListed: Boolean, domains: List<String>, schemes: List<String?>,
             trusted: Set<String> = browsers): String? {
        if (packageName == null || packageName !in trusted || !signedAsListed) return null
        val i = domains.indexOfFirst { it.isNotBlank() }
        if (i < 0) return null
        val host = siteToHost(domains[i]) ?: return null
        val scheme = schemes.getOrNull(i)?.lowercase()
        val local = host == "localhost" || host == "127.0.0.1"
        if (scheme != null && scheme != "https" && !(scheme == "http" && local)) return null
        return host
    }

    /** Not served as apps: Android's own screens, whose passwords are no site's. */
    val notApps = setOf("android", "com.android.systemui", "com.android.settings")

    /** Where a sign-in field of an app is: on the page it says it shows ([domain]), or its own ([web] false, no domain). */
    class FieldPlace(val domain: String?, val scheme: String?, val web: Boolean)

    /** What an app's form shows: its own fields ([site] null) or one site's page. */
    class AppPage(val site: String?)

    /**
     * The page an app's sign-in fields are on, or null: not served. All its
     * own, or all on one site over https. The domain is the app's word, so it
     * only narrows: a page in an app gets that site's logins and no other,
     * never those of the site the app itself is linked to (a link opened
     * inside a social app must not get the social site's password).
     */
    fun appPage(fields: List<FieldPlace>): AppPage? {
        if (fields.isEmpty()) return null
        val hosts = fields.map { f ->
            if (f.domain.isNullOrBlank()) { if (f.web) return null else null }
            else {
                if (f.scheme != null && !f.scheme.equals("https", ignoreCase = true)) return null
                siteToHost(f.domain) ?: return null
            }
        }
        if (hosts.all { it == null }) return AppPage(null)
        if (hosts.any { it == null } || hosts.map { siteKey(it!!) }.distinct().size != 1) return null
        return AppPage(hosts.first())
    }

    /**
     * A one-time-code field, by its words (name, id and the browser's label,
     * lowercase) when the page gave it no code hint: the extension's rule
     * (extension/background.js fillInPage). "code" or "token" alone counts on
     * a [short] field only (4 to 10 characters, or a tel or number box). A
     * field about a password, or a backup code, is never one (Vulti has no
     * backup code to give).
     */
    fun codeField(words: String, short: Boolean): Boolean {
        if (Regex("password|passwort|backup|recovery").containsMatchIn(words)) return false
        return codeWord.containsMatchIn(words) || (short && Regex("code|token").containsMatchIn(words))
    }

    private val codeWord = Regex("(^|[^a-z])(otp|totp|mfa|2fa|one.?time|onetime|passcode)|verif|auth.?code|security.?code|token.?code|two.?factor|2.?step")

    /**
     * A row of one-character boxes, one per digit of a code: the indexes of
     * [maxLengths] (each text box's maxlength, in page order) that are 1,
     * when there are 4 to 8 of them; else none. The fill puts one digit in
     * each when the code has that many.
     */
    fun codeBoxes(maxLengths: List<Int>): List<Int> {
        val ones = maxLengths.indices.filter { maxLengths[it] == 1 }
        return if (ones.size in 4..8) ones else emptyList()
    }

    /**
     * The username box of a username-first step (no password box yet), by its
     * words when it has no username or email hint: the extension's rule.
     */
    fun userField(words: String): Boolean = Regex("user|email|e-mail|login|phone|mobile|(^|[^a-z])tel").containsMatchIn(words)
}
