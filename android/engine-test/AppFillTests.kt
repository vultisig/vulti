// Fill in apps (engine/AppLinks.kt, AutofillPolicy.appPage): which site's
// logins an app may have, without a phone.
import com.vulti.engine.*
import com.vulti.engine.AppLinks.Answer

private val real = "ab".repeat(32)
private val fake = "cd".repeat(32)
private fun app(vararg signers: String, past: List<String> = emptyList(), pkg: String = "com.shop.app") = AppCaller(pkg, "Shop", signers.toList(), past)
private fun colons(hex: String) = hex.uppercase().chunked(2).joinToString(":")
private fun file(cert: String, pkg: String = "com.shop.app", relation: String = "delegate_permission/common.get_login_creds", namespace: String = "android_app") =
    """[{"relation":["$relation"],"target":{"namespace":"$namespace","package_name":"$pkg","sha256_cert_fingerprints":["${colons(cert)}"]}}]"""

fun appFillUnits() {
    fun place(d: String?, s: String? = "https", web: Boolean = d != null) = AutofillPolicy.FieldPlace(d, s, web)
    fun page(vararg f: AutofillPolicy.FieldPlace) = AutofillPolicy.appPage(f.toList())
    check(page(place(null), place(null)).let { it != null && it.site == null }, "app fill: an app's own fields")
    check(page(place("accounts.shop.example"), place("shop.example"))?.site == "accounts.shop.example", "app fill: one site's page in an app")
    check(page(place("shop.example"), place("evil.example")) == null && page(place("shop.example"), place(null)) == null,
        "app fill: fields on two sites, or half on a page, are not served")
    check(page(place("shop.example", "http")) == null && page(place(null, web = true)) == null && page() == null,
        "app fill: a page without https or that names no site is not served")

    check(AppLinks.read(file(real), app(real)) == Answer.LISTED &&
        AppLinks.read(file(real, relation = "delegate_permission/common.handle_all_urls"), app(real)) == Answer.LISTED, "app links: listed with its certificate")
    check(AppLinks.read(file(real), app(fake)) == Answer.OTHER_SIGNER, "app links: the same name signed by someone else")
    check(AppLinks.read(file(real), app(real, fake)) == Answer.OTHER_SIGNER, "app links: every one of several signers must be listed")
    check(AppLinks.read(file(real), app(real, pkg = "com.other.app")) == Answer.NOT_LISTED &&
        AppLinks.read(file(real, namespace = "web"), app(real)) == Answer.NOT_LISTED &&
        AppLinks.read(file(real, relation = "delegate_permission/common.share_location"), app(real)) == Answer.NOT_LISTED,
        "app links: another app, target or relation is no yes")
    check(listOf("", "{}", "<html>", "[1,null,{\"relation\":3}]", "[".repeat(100_000)).all { AppLinks.read(it, app(real)) == Answer.NOT_LISTED },
        "app links: a file that is none says nothing")

    check(AppLinks.hosts("login.shop.example") == listOf("shop.example", "www.shop.example", "login.shop.example") &&
        AppLinks.hosts("192.168.1.4").isEmpty() && AppLinks.hosts("localhost").isEmpty() && AppLinks.hosts("[::1]").isEmpty(),
        "app links: only the login's own site is asked, never an address or a local name")
    val asked = ArrayList<String>()
    check(AppLinks.ask("shop.example", app(real)) { h -> asked += h; if (h == "www.shop.example") file(real) else null } == Answer.LISTED &&
        asked == listOf("shop.example", "www.shop.example"), "app links: the www host's file counts")
    check(AppLinks.ask("shop.example", app(real)) { throw java.io.IOException("offline") } == Answer.UNREACHABLE &&
        AppLinks.ask("shop.example", app(real)) { h -> if (h == "shop.example") null else throw java.io.IOException("x") } == Answer.UNREACHABLE &&
        AppLinks.ask("shop.example", app(real)) { null } == Answer.NOT_LISTED &&
        AppLinks.ask("shop.example", app(fake)) { h -> if (h == "shop.example") file(real) else throw java.io.IOException("x") } == Answer.OTHER_SIGNER,
        "app links: no answer, no file and another signer are told apart")

    check(AppLinks.nameGuess("com.netflix.mediaclient") == "netflix" && AppLinks.nameGuess("au.com.northbank.bank") == "northbank" &&
        AppLinks.nameGuess("de.bahn.navigator") == "bahn" && AppLinks.nameGuess("com.android.vending") == null && AppLinks.nameGuess("io.github.someone.app") == null,
        "app fill: the first search by the package's name")
    check(AppLinks.siteGuess("com.netflix.mediaclient") == "netflix.com" && AppLinks.siteGuess("au.com.northbank.bank") == "northbank.com.au" &&
        AppLinks.siteGuess("com.android.vending") == "" && AppLinks.siteGuess("com.my_app.x") == "", "app fill: the Site field of a login saved from an app")

    val one = AppLink("com.shop.app", listOf(real), "shop.example")
    check(one.isFor(app(real)) && !one.isFor(app(fake)) && !one.isFor(app(real, pkg = "com.other.app")), "app links: kept for that app and certificate")
    check(one.isFor(app(fake, past = listOf(real))) && !one.isFor(app(fake, real)), "app links: a certificate the app replaced still counts; more signers do not")
    val two = AppLinks.plus(listOf(one), AppLink("com.shop.app", listOf(real), "pay.example"))
    check(AppLinks.siteFor(two, app(real), null) == "pay.example" && AppLinks.siteFor(two, app(real), "www.shop.example") == "shop.example" &&
        AppLinks.siteFor(two, app(real), "evil.example") == null && AppLinks.siteFor(two, app(fake), null) == null,
        "app links: the last site for the app's own fields, only the page's own for a page")
    check(AppLinks.plus(two, one).map { it.site } == listOf("shop.example", "pay.example") && AppLinks.fromJson(AppLinks.toJson(two)) == two, "app links: kept once, newest first")
}
