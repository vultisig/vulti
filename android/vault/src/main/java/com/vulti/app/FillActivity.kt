// Fill = the Get flow for the requesting site: biometrics, then ONE quick-store
// lookup, then the login(s) go back to the browser. No login: nothing is
// filled and the user sees "None found".
//
// In an app (no browser to name the site): the site the app is linked to
// answers, as a browser's would. Without a link the user picks a login, its
// site is asked if this is its app (engine/AppLinks.kt), and the app is
// linked to that site from then on.
package com.vulti.app

import com.vulti.engine.tooManyTries
import android.app.Activity
import android.app.PendingIntent
import android.app.assist.AssistStructure
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.view.autofill.AutofillManager
import android.service.autofill.Dataset
import android.service.autofill.FillResponse
import android.service.autofill.Presentations
import androidx.activity.compose.setContent
import androidx.fragment.app.FragmentActivity
import com.vulti.app.ui.AppCheckDialog
import com.vulti.app.ui.CodeBackDialog
import com.vulti.app.ui.FillSearchDialog
import com.vulti.engine.AppCaller
import com.vulti.engine.AppLinks
import com.vulti.engine.MyAsk
import com.vulti.engine.siteKey
import com.vulti.app.ui.NoneFoundDialog
import uniffi.vulti_ffi.Credential
import uniffi.vulti_ffi.FoundLogin
import java.util.concurrent.Executors
import com.vulti.engine.tr

class FillActivity : FragmentActivity() {
    private val io = Executors.newSingleThreadExecutor()
    /**
     * This fill's run: it belongs to the vault in front when it began, and
     * every step reads that vault and no other. While it shows, no other
     * vault comes to the front; if one did (in the app, with this in the
     * background), the run is over and nothing is filled.
     */
    private lateinit var flow: com.vulti.engine.OutsideFlow

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        flow = Controller.get(this).beginOutside()
        if (!BuildConfig.DEBUG) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setResult(Activity.RESULT_CANCELED)
        val structure: AssistStructure? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(AutofillManager.EXTRA_ASSIST_STRUCTURE, AssistStructure::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(AutofillManager.EXTRA_ASSIST_STRUCTURE)
        }
        val form = structure?.let { FormParser.parse(this, it) }
        if (form != null && savedInstanceState == null && intent.getBooleanExtra(EXTRA_CARDS, false)) {
            val controller = Controller.get(this)
            window.decorView.post { askCard(controller, form) }
            return
        }
        val app = form?.app
        if (form != null && app != null && savedInstanceState == null) {
            val controller = Controller.get(this)
            val pick = intent.getBooleanExtra(EXTRA_PICK, false)
            window.decorView.post { askApp(controller, form, app, pick) }
            return
        }
        val site = form?.site
        if (form == null || site == null || savedInstanceState != null) { finish(); return }
        val controller = Controller.get(this)
        // Prompt once the activity is up (BiometricPrompt attaches a fragment).
        window.decorView.post { ask(controller, form, site) }
    }

    /** The logins that fill something here go back to the form. */
    private fun fill(controller: Controller, form: FormInfo, site: String, found: List<Credential>) {
        // Its code's piece to the vault's other devices, which show "<site> 2FA".
        if (!flow.filled(site, found, Controller.MAX_FILL_PIECES)) { finish(); return }
        val response = FillResponse.Builder()
        found.mapNotNull { FormParser.dataset(packageName, form, it) }.forEach { response.addDataset(it) }
        if (form.app != null && form.appPage == null) response.addDataset(another(form))
        setResult(Activity.RESULT_OK, Intent().putExtra(AutofillManager.EXTRA_AUTHENTICATION_RESULT, response.build()))
        finish()
    }

    /** The last row in an app: pick another login (linked to the wrong site, or an account saved elsewhere). */
    private fun another(form: FormInfo): Dataset {
        val sender = PendingIntent.getActivity(this, REQUEST_PICK, Intent(this, FillActivity::class.java).putExtra(EXTRA_PICK, true),
            PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_MUTABLE).intentSender
        val rv = FormParser.presentation(packageName, tr("Another login…"))
        val ids = form.usernameIds + form.passwordIds + form.codeIds
        return if (Build.VERSION.SDK_INT >= 33) {
            val b = Dataset.Builder(Presentations.Builder().setMenuPresentation(rv).build())
            ids.forEach { b.setField(it, null) }
            b.setAuthentication(sender).build()
        } else {
            @Suppress("DEPRECATION")
            val b = Dataset.Builder(rv)
            @Suppress("DEPRECATION")
            ids.forEach { b.setValue(it, null) }
            b.setAuthentication(sender).build()
        }
    }

    // ---------------------------------------------------------------- in an app

    /** One approval: the linked site's logins, or the first search, by the app's name. */
    private fun askApp(controller: Controller, form: FormInfo, app: AppCaller, pick: Boolean) {
        val wait = flow.quick.waitSeconds()
        if (wait > 0) { setContent { NoneFoundDialog(onDone = ::finish, title = tooManyTries(wait)) }; return }
        val page = form.appPage
        val guess = AppLinks.nameGuess(app.packageName)
        Biometrics.prompt(this, tr("Get {0}", page ?: app.label)) { ok ->
            if (!ok || flow.gone) { finish(); return@prompt }
            flow.quick.approved()
            io.execute {
                try { if (flow.quick.isDirty) flow.quick.rebuildIfApproved() } catch (_: Exception) {}
                val linked = if (pick) null else try { flow.quick.appSite(app, page) } catch (e: Exception) { null }
                val site = linked ?: page
                if (site != null) {
                    val found = try { flow.quick.lookup(site) } catch (e: Exception) { emptyList() }
                    val fits = found.filter { FormParser.dataset(packageName, form, it) != null }
                    val pieces = pieces(form, found)
                    runOnUiThread {
                        val go = {
                            if (fits.isNotEmpty()) fill(controller, form, site, fits) else askBack(controller, form, site, pieces)
                        }
                        when {
                            fits.isEmpty() && pieces.isEmpty() -> if (page == null) searchApp(controller, form, app, guess, null) else noneFound()
                            linked != null -> go()
                            else -> confirm(controller, app, site, go)
                        }
                    }
                } else {
                    val got = if (guess == null) null else fitting(form, try { flow.quick.find(guess) } catch (e: Exception) { emptyList() })
                    runOnUiThread { searchApp(controller, form, app, guess, got) }
                }
            }
        }
    }

    /** The search for an app's login, with the first one's result already in it. */
    private fun searchApp(controller: Controller, form: FormInfo, app: AppCaller, first: String?, got: List<FoundLogin>?) {
        showSearch(controller, form, app.label, got, title = tr("Choose a login for {0}", app.label),
            intro = tr("The one you pick is filled here, and its site's logins are offered in this app from now on."), first = first ?: "") { login ->
            confirm(controller, app, login.site) {
                val d = dataset(form, login)
                if (d != null && flow.filledInApp(login)) give(d) else finish()
            }
        }
    }

    /**
     * Before [site]'s login goes to [app] for the first time: the site is
     * asked, and if it does not list the app, the user. Then linked, except
     * when the site could not be reached: it is asked again next time.
     */
    private fun confirm(controller: Controller, app: AppCaller, site: String, then: () -> Unit) {
        val answer = androidx.compose.runtime.mutableStateOf<AppLinks.Answer?>(null)
        fun go(a: AppLinks.Answer) {
            if (a == AppLinks.Answer.UNREACHABLE) { then(); return }
            io.execute {
                try { flow.quick.linkApp(app, site) } catch (_: Exception) {}
                runOnUiThread(then)
            }
        }
        // Settled before for this site: not asked again, only linked as the last one.
        if (flow.quick.appSiteKnown(app, site) != null) { go(AppLinks.Answer.LISTED); return }
        setContent { AppCheckDialog(app, siteKey(site) ?: site, answer.value, onFill = { answer.value?.let(::go) }, onDone = ::finish) }
        io.execute {
            val a = AppLinks.ask(site, app)
            runOnUiThread { if (!isFinishing) { if (a == AppLinks.Answer.LISTED) go(a) else answer.value = a } }
        }
    }

    /** One login back to the form: at once after "Another login" (the row asked for one), else as the list's one row. */
    private fun give(d: Dataset) {
        if (flow.gone) { finish(); return }
        val result: android.os.Parcelable = if (intent.getBooleanExtra(EXTRA_PICK, false)) d else FillResponse.Builder().addDataset(d).build()
        setResult(Activity.RESULT_OK, Intent().putExtra(AutofillManager.EXTRA_AUTHENTICATION_RESULT, result))
        finish()
    }

    /** On a code field: the logins with only this phone's piece of their codes. */
    private fun pieces(form: FormInfo, found: List<Credential>) = if (form.codeIds.isEmpty()) emptyList()
        else found.filter { c -> c.totp?.let { it.piece.toInt() != 0 && !it.fixed } == true }

    /** Only logins that fill something here. */
    private fun fitting(form: FormInfo, got: List<FoundLogin>) =
        got.filter { it.file == null && it.card == null && it.item == null && dataset(form, it) != null }

    private fun ask(controller: Controller, form: FormInfo, site: String) {
        // Refused before the user check: too many lookups lately.
        val wait = flow.quick.waitSeconds()
        if (wait > 0) { setContent { NoneFoundDialog(onDone = ::finish, title = tooManyTries(wait)) }; return }
        Biometrics.prompt(this, tr("Get {0}", site)) { ok ->
            if (!ok || flow.gone) { finish(); return@prompt }
            flow.quick.approved()
            io.execute {
                // While unlocked with a stale quick store, this approval also brings it up to date.
                try { if (flow.quick.isDirty) flow.quick.rebuildIfApproved() } catch (_: Exception) {}
                val found = try { flow.quick.lookup(site) } catch (e: Exception) { emptyList() }
                runOnUiThread {
                    // Only logins that fill something here: on a code-only form, those with a code.
                    val datasets = found.mapNotNull { FormParser.dataset(packageName, form, it) }
                    // A code field, and the logins here have only this phone's piece of their codes.
                    val pieces = pieces(form, found)
                    if (datasets.isEmpty() && pieces.isNotEmpty()) {
                        askBack(controller, form, site, pieces)
                    } else if (datasets.isEmpty()) {
                        search(controller, form, site)
                    } else {
                        fill(controller, form, site, found.filter { FormParser.dataset(packageName, form, it) != null })
                    }
                }
            }
        }
    }

    /** A card form: unlocked only; the cards come from the open vault, not the quick store. */
    private fun askCard(controller: Controller, form: FormInfo) {
        Biometrics.prompt(this, tr("Fill a card")) { ok ->
            // (The vault of the home this fill began in: one that went from the front meanwhile fills nothing.)
            val v = flow.vault
            if (!ok || flow.gone || v == null || v.isDecoy) { finish(); return@prompt }
            val datasets = CardForm.cards(v.contents.entries).mapNotNull { CardForm.dataset(packageName, form.cards, it) }
            if (datasets.isEmpty()) { noneFound(); return@prompt }
            val response = FillResponse.Builder()
            datasets.forEach { response.addDataset(it) }
            setResult(Activity.RESULT_OK, Intent().putExtra(AutofillManager.EXTRA_AUTHENTICATION_RESULT, response.build()))
            finish()
        }
    }

    /**
     * None saved for [site]: the user may look for a login saved under
     * another site or name (the locked home's Get, its own user check) and
     * pick one. It is filled here, and [site] joins that login's alternate
     * sites (SPEC.md 6.32), so the next fill finds it at once.
     */
    private fun search(controller: Controller, form: FormInfo, site: String) = showSearch(controller, form, site) { login ->
        val d = dataset(form, login)
        if (d != null) { if (flow.filledOn(site, login)) give(d) else finish() }
    }

    private fun showSearch(controller: Controller, form: FormInfo, site: String, got: List<FoundLogin>? = null, title: String = tr("None found for {0}", site),
                           intro: String = tr("Saved under another site? Look for it; the one you pick is filled here, and {0} is added to it as an alternate site.", site),
                           first: String = "", onPick: (FoundLogin) -> Unit) {
        val found = androidx.compose.runtime.mutableStateOf(got)
        val busy = androidx.compose.runtime.mutableStateOf(false)
        val problem = androidx.compose.runtime.mutableStateOf<String?>(null)
        setContent {
            FillSearchDialog(site = site, title = title, intro = intro, first = first, found = found.value, busy = busy.value, problem = problem.value,
                onGet = { typed ->
                    val wait = flow.quick.waitSeconds()
                    if (wait > 0) { problem.value = tooManyTries(wait); return@FillSearchDialog }
                    problem.value = null
                    Biometrics.prompt(this, tr("Get {0}", typed.trim())) { ok ->
                        if (!ok) return@prompt
                        if (flow.gone) { finish(); return@prompt }
                        flow.quick.approved()
                        busy.value = true
                        io.execute {
                            val fits = fitting(form, try { flow.quick.find(typed) } catch (e: Exception) { emptyList() })
                            runOnUiThread { busy.value = false; found.value = fits }
                        }
                    }
                },
                onPick = onPick,
                onDone = ::finish)
        }
    }

    /**
     * A code field, and the login's code needs two devices (SPEC.md 6.23):
     * this phone's piece goes to the vault's other devices with the ask to
     * send the code back. Send code there, and it is filled here.
     */
    private fun askBack(controller: Controller, form: FormInfo, site: String, logins: List<Credential>) {
        val picked = androidx.compose.runtime.mutableStateOf(logins.singleOrNull())
        val state = androidx.compose.runtime.mutableStateOf("asking")
        var polling = false
        fun start(c: Credential) {
            if (polling) return
            polling = true
            picked.value = c
            io.execute {
                // The watch, when it is near and showing Vulti, gives the rest here and now.
                if (c.totp != null && controller.hasWatchHere()) controller.awaitWatch()
                val whole = c.totp?.takeIf { controller.watchFor(it) != null }?.let { controller.watchCode(it) }
                val d = whole?.let { FormParser.dataset(packageName, form, Credential(c.username, "", null), code = codeNow(it)) }
                if (d != null) {
                    runOnUiThread {
                        if (flow.gone) { finish(); return@runOnUiThread }
                        setResult(Activity.RESULT_OK, Intent().putExtra(AutofillManager.EXTRA_AUTHENTICATION_RESULT,
                            FillResponse.Builder().addDataset(d).build()))
                        finish()
                    }
                    return@execute
                }
                val id = flow.askCodeBack(site, c)
                if (id == null) { runOnUiThread { state.value = "ended" }; return@execute }
                while (!isFinishing && !isDestroyed) {
                    val a = flow.codeBack(id)
                    val code = a?.current()?.takeIf { it.second > 3 }?.first ?: a?.following()
                    if (a?.state == MyAsk.State.GIVEN && code != null) {
                        runOnUiThread {
                            val d = FormParser.dataset(packageName, form, Credential(c.username, "", null), code = code)
                            if (d == null || flow.gone) { state.value = "ended"; return@runOnUiThread }
                            setResult(Activity.RESULT_OK, Intent().putExtra(AutofillManager.EXTRA_AUTHENTICATION_RESULT,
                                FillResponse.Builder().addDataset(d).build()))
                            finish()
                        }
                        return@execute
                    }
                    if (a == null || a.state == MyAsk.State.ENDED || a.state == MyAsk.State.DECLINED || a.state == MyAsk.State.GIVEN) {
                        runOnUiThread { state.value = if (a?.state == MyAsk.State.DECLINED) "declined" else "ended" }
                        return@execute
                    }
                    Thread.sleep(400)
                }
            }
        }
        picked.value?.let { start(it) }
        setContent {
            CodeBackDialog(site = site, logins = logins, picked = picked.value, state = state.value, onPick = { start(it) }, onDone = ::finish)
        }
    }

    /** The code of [t]; in its last 3 seconds, the one after it. */
    private fun codeNow(t: uniffi.vulti_ffi.Totp): String {
        val now = System.currentTimeMillis().toULong() / 1000u
        val c = uniffi.vulti_ffi.totpCode(t, now)
        return if (c.secondsRemaining > 3u) c.code else uniffi.vulti_ffi.totpCode(t, now + c.secondsRemaining.toULong()).code
    }

    private fun dataset(form: FormInfo, login: FoundLogin) =
        FormParser.dataset(packageName, form, Credential(login.username, login.password, login.totp))

    companion object {
        const val EXTRA_CARDS = "com.vulti.app.FILL_CARDS"
        /** In an app, "Another login": the search, whatever the app is linked to. */
        const val EXTRA_PICK = "com.vulti.app.FILL_PICK"
        private const val REQUEST_PICK = 0
    }

    private fun noneFound() = setContent { NoneFoundDialog(onDone = ::finish) }


    override fun onStart() { super.onStart(); flow.shown() }
    override fun onStop() { flow.hidden(); super.onStop() }

    override fun onDestroy() {
        flow.end()
        io.shutdown()
        super.onDestroy()
    }
}
