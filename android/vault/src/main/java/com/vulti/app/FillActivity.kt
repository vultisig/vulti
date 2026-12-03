// Fill = the Get flow for the requesting site: biometrics, then ONE quick-store
// lookup, then the login(s) go back to the browser. No login: nothing is
// filled and the user sees "None found".
package com.vulti.app

import com.vulti.engine.tooManyTries
import android.app.Activity
import android.app.assist.AssistStructure
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.view.autofill.AutofillManager
import android.service.autofill.FillResponse
import androidx.activity.compose.setContent
import androidx.fragment.app.FragmentActivity
import com.vulti.app.ui.NoneFoundDialog
import java.util.concurrent.Executors

class FillActivity : FragmentActivity() {
    private val io = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
        val site = form?.site
        if (form == null || site == null || savedInstanceState != null) { finish(); return }
        val controller = Controller.get(this)
        // Prompt once the activity is up (BiometricPrompt attaches a fragment).
        window.decorView.post { ask(controller, form, site) }
    }

    private fun ask(controller: Controller, form: FormInfo, site: String) {
        // Refused before the user check: too many lookups lately.
        val wait = controller.quick.waitSeconds()
        if (wait > 0) { setContent { NoneFoundDialog(onDone = ::finish, title = tooManyTries(wait)) }; return }
        Biometrics.prompt(this, "Get $site") { ok ->
            if (!ok) { finish(); return@prompt }
            controller.quick.approved()
            io.execute {
                // While unlocked with a stale quick store, this approval also brings it up to date.
                try { if (controller.quick.isDirty) controller.quick.rebuildIfApproved() } catch (_: Exception) {}
                val found = try { controller.quick.lookup(site) } catch (e: Exception) { emptyList() }
                runOnUiThread {
                    // Only logins that fill something here: on a code-only form, those with a code.
                    val datasets = found.mapNotNull { FormParser.dataset(packageName, form, it) }
                    if (datasets.isEmpty()) {
                        noneFound()
                    } else {
                        // Its code's piece to the vault's other devices, which show "<site> 2FA".
                        controller.filled(site, found.filter { FormParser.dataset(packageName, form, it) != null })
                        val response = FillResponse.Builder()
                        datasets.forEach { response.addDataset(it) }
                        setResult(Activity.RESULT_OK, Intent().putExtra(AutofillManager.EXTRA_AUTHENTICATION_RESULT, response.build()))
                        finish()
                    }
                }
            }
        }
    }

    /** A card form: unlocked only; the cards come from the open vault, not the quick store. */
    private fun askCard(controller: Controller, form: FormInfo) {
        Biometrics.prompt(this, "Fill a card") { ok ->
            val v = controller.vault
            if (!ok || v == null || v.isDecoy) { finish(); return@prompt }
            val datasets = CardForm.cards(v.contents.entries).mapNotNull { CardForm.dataset(packageName, form.cards, it) }
            if (datasets.isEmpty()) { noneFound(); return@prompt }
            val response = FillResponse.Builder()
            datasets.forEach { response.addDataset(it) }
            setResult(Activity.RESULT_OK, Intent().putExtra(AutofillManager.EXTRA_AUTHENTICATION_RESULT, response.build()))
            finish()
        }
    }

    companion object { const val EXTRA_CARDS = "com.vulti.app.FILL_CARDS" }

    private fun noneFound() = setContent { NoneFoundDialog(onDone = ::finish) }

    override fun onDestroy() {
        io.shutdown()
        super.onDestroy()
    }
}
