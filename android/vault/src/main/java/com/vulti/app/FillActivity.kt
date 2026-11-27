// Fill = the Get flow for the requesting site: biometrics, then ONE quick-store
// lookup, then the login(s) go back to the browser. No login: nothing is
// filled and the user sees "None found".
package com.vulti.app

import android.app.Activity
import android.app.assist.AssistStructure
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.view.autofill.AutofillManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.service.autofill.FillResponse
import androidx.fragment.app.FragmentActivity
import java.util.concurrent.Executors

class FillActivity : FragmentActivity() {
    private val io = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setResult(Activity.RESULT_CANCELED)
        val structure: AssistStructure? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(AutofillManager.EXTRA_ASSIST_STRUCTURE, AssistStructure::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(AutofillManager.EXTRA_ASSIST_STRUCTURE)
        }
        val form = structure?.let { FormParser.parse(it) }
        val site = form?.site
        if (form == null || site == null || savedInstanceState != null) { finish(); return }
        val controller = Controller.get(this)
        // Prompt once the activity is up (BiometricPrompt attaches a fragment).
        window.decorView.post { ask(controller, form, site) }
    }

    private fun ask(controller: Controller, form: FormInfo, site: String) {
        Biometrics.prompt(this, "Get $site") { ok ->
            if (!ok) { finish(); return@prompt }
            controller.quick.approved()
            io.execute {
                // While unlocked with a stale quick store, this approval also brings it up to date.
                try { if (controller.quick.isDirty) controller.quick.rebuildIfApproved() } catch (_: Exception) {}
                val found = try { controller.quick.lookup(site) } catch (e: Exception) { emptyList() }
                runOnUiThread {
                    if (found.isEmpty()) {
                        noneFound()
                    } else {
                        val response = FillResponse.Builder()
                        found.forEach { response.addDataset(FormParser.dataset(packageName, form, it)) }
                        setResult(Activity.RESULT_OK, Intent().putExtra(AutofillManager.EXTRA_AUTHENTICATION_RESULT, response.build()))
                        finish()
                    }
                }
            }
        }
    }

    private fun noneFound() {
        val d = resources.displayMetrics.density
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding((24 * d).toInt(), (24 * d).toInt(), (24 * d).toInt(), (24 * d).toInt())
        }
        box.addView(TextView(this).apply { text = "None found"; textSize = 20f; gravity = Gravity.CENTER },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        box.addView(Button(this).apply { text = "Done"; isAllCaps = false; setOnClickListener { finish() } },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = (16 * d).toInt() })
        setContentView(box)
    }

    override fun onDestroy() {
        io.shutdown()
        super.onDestroy()
    }
}
