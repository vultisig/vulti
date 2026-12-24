// Fill in apps (SPEC.md "Android autofill"): which site's login an app may
// have. Android names the app (its package, which the system checks) and its
// signing certificate; nothing in either says which site the app belongs to.
// Two things do, and only these:
// - the site itself: its Digital Asset Links file
//   (https://<site>/.well-known/assetlinks.json) lists its apps with their
//   certificates;
// - the user, who is told when the site does not list the app, and fills anyway.
// Plain Kotlin, so all of it is tested on the JVM.
package com.vulti.engine

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * The app a form is in. [signers]: the SHA-256 of its signing certificate
 * (several when it is signed by several at once), lowercase hex; [past]: the
 * earlier certificates its signature proves it replaced.
 */
class AppCaller(val packageName: String, val label: String, val signers: List<String>, val past: List<String> = emptyList())

/** "This app gets this site's logins": the app by package and certificate, [site] as [siteKey]. */
data class AppLink(val packageName: String, val signers: List<String>, val site: String) {
    /** The same app: the same certificates, or one its present certificate replaced. */
    fun isFor(app: AppCaller): Boolean = packageName == app.packageName && signers.isNotEmpty() &&
        (signers.toSet() == app.signers.toSet() || (signers.size == 1 && app.signers.size == 1 && signers[0] in app.past))
}

object AppLinks {
    /** What a site's file says about an app. */
    enum class Answer {
        /** It lists the app with this certificate. */
        LISTED,
        /** It lists an app of this name, signed by someone else: a copy, or a build from another store. */
        OTHER_SIGNER,
        /** It has no such app, or no file. */
        NOT_LISTED,
        /** No answer (offline, a server error): nothing is known. */
        UNREACHABLE,
    }

    /** Links kept, the newest first. */
    const val KEPT = 60

    private val relations = setOf("delegate_permission/common.get_login_creds", "delegate_permission/common.handle_all_urls")

    /** A file's answer. "include" statements (files at other addresses) are not followed. */
    fun read(file: String, app: AppCaller): Answer {
        if (app.signers.isEmpty()) return Answer.NOT_LISTED
        val list = try { Json.parse(file) as? List<*> } catch (e: Exception) { null } catch (e: StackOverflowError) { null }
        var other = false
        for (s in list.orEmpty()) {
            val m = s as? Map<*, *> ?: continue
            if ((m["relation"] as? List<*>).orEmpty().none { it in relations }) continue
            val t = m["target"] as? Map<*, *> ?: continue
            if (t["namespace"] != "android_app" || t["package_name"] != app.packageName) continue
            val certs = (t["sha256_cert_fingerprints"] as? List<*>).orEmpty().mapNotNull { (it as? String)?.replace(":", "")?.lowercase() }
            if (certs.containsAll(app.signers)) return Answer.LISTED
            other = true
        }
        return if (other) Answer.OTHER_SIGNER else Answer.NOT_LISTED
    }

    /**
     * Where [site]'s file may be: its registrable domain (what a login is
     * found by), that domain's www (a redirect is not followed), and the
     * host the login is saved for. None for an address or a local name.
     */
    fun hosts(site: String): List<String> {
        val host = siteToHost(site) ?: return emptyList()
        val key = siteKey(host) ?: return emptyList()
        if ('.' !in key || ':' in key || key.all { it.isDigit() || it == '.' }) return emptyList()
        return listOf(key, "www.$key", host).distinct()
    }

    /** Asks [site] itself, and nobody else, about [app]. Blocks on the network. [fetch]: a host's file, null when it has none. */
    fun ask(site: String, app: AppCaller, fetch: (String) -> String? = ::assetLinks): Answer {
        var best: Answer? = null
        val end = System.nanoTime() + 12_000_000_000L
        for (h in hosts(site)) {
            if (System.nanoTime() > end) break
            val a = try { fetch(h)?.let { read(it, app) } ?: Answer.NOT_LISTED } catch (e: Exception) { Answer.UNREACHABLE }
            if (a == Answer.LISTED) return a
            // Another certificate outweighs all; a host that gave no answer, one that has no file.
            if (best == null || a == Answer.OTHER_SIGNER || (a == Answer.UNREACHABLE && best == Answer.NOT_LISTED)) best = a
        }
        return best ?: Answer.NOT_LISTED
    }

    private const val MAX_FILE = 1 shl 20

    /** `GET https://<host>/.well-known/assetlinks.json`: no redirect, no cookies, nothing about the app or the login in it. */
    private fun assetLinks(host: String): String? {
        val c = URL("https://$host/.well-known/assetlinks.json").openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 4_000
            c.readTimeout = 4_000
            c.useCaches = false
            c.instanceFollowRedirects = false
            c.setRequestProperty("User-Agent", "Vulti")
            val code = c.responseCode
            if (code in 300..499) return null
            if (code != 200) throw IOException("HTTP $code")
            val out = ByteArrayOutputStream()
            c.inputStream.use { s ->
                val b = ByteArray(16 * 1024)
                while (true) {
                    val n = s.read(b)
                    if (n < 0) break
                    out.write(b, 0, n)
                    if (out.size() > MAX_FILE) throw IOException("too long")
                }
            }
            return out.toString("UTF-8")
        } finally { c.disconnect() }
    }

    // ---------------------------------------------------- a first guess, by the package name

    private val generic = setOf("com", "co", "net", "org", "gov", "edu", "ac")

    /** The package's name parts that name its owner's domain, last first ("com.netflix.x" -> netflix, com). */
    private fun owner(packageName: String): List<String>? {
        val p = packageName.lowercase().split('.')
        if (p.size < 2 || p[0] == "android" || (p[0] == "com" && p[1] == "android") || (p[0] == "io" && p[1] == "github")) return null
        val n = if (p[0].length == 2 && p[1] in generic && p.size > 2) 3 else 2
        return p.take(n).reversed()
    }

    /**
     * What to look for first: "netflix" for com.netflix.mediaclient. Only
     * the search's first words: it gives the app nothing by itself.
     */
    fun nameGuess(packageName: String): String? = owner(packageName)?.first()?.takeIf { getQuery(it) != null }

    /** The Site field of a login saved from an app, for the user to check: "netflix.com". "" when the name says nothing. */
    fun siteGuess(packageName: String): String = owner(packageName)?.joinToString(".")?.let { siteToHost(it) } ?: ""

    // -------------------------------------------------------------------- the stored links

    fun toJson(links: List<AppLink>): String = Json.write(links.map { listOf(it.packageName, it.signers, it.site) })

    fun fromJson(text: String): List<AppLink> = (Json.parse(text) as? List<*>).orEmpty().mapNotNull { x ->
        val l = x as? List<*> ?: return@mapNotNull null
        AppLink(l.getOrNull(0) as? String ?: return@mapNotNull null,
            (l.getOrNull(1) as? List<*>).orEmpty().map { it as? String ?: return@mapNotNull null },
            l.getOrNull(2) as? String ?: return@mapNotNull null)
    }

    /** [links] with [link] first; an earlier one for the same app and site goes. */
    fun plus(links: List<AppLink>, link: AppLink): List<AppLink> =
        (listOf(link) + links.filterNot { it.packageName == link.packageName && it.site == link.site }).take(KEPT)

    /** The site [app] is linked to: [page]'s when it shows a web page, else the one linked last. */
    fun siteFor(links: List<AppLink>, app: AppCaller, page: String?): String? {
        val own = links.filter { it.isFor(app) }
        return if (page == null) own.firstOrNull()?.site else siteKey(page)?.let { k -> own.firstOrNull { it.site == k }?.site }
    }
}
