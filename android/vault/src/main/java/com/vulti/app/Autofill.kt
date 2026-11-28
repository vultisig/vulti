// Android autofill service: Fill = the Get flow, Save = the Add flow
// (APP-UI.md "Open in app"). No Google Play services: this is the platform
// android.service.autofill API, which Chrome (135+, with "Autofill using
// another service" chosen in its settings) and other browsers call natively.
//
// Fill: the response is locked behind FillActivity (authentication), which
// asks for biometrics and does ONE quick-store lookup for the requesting site.
// Save: hands the typed login to MainActivity through an in-memory token; the
// app saves it as an entry if unlocked, as a locked save otherwise.
package com.vulti.app

import android.app.PendingIntent
import android.app.assist.AssistStructure
import android.content.Intent
import android.os.Build
import android.os.CancellationSignal
import android.service.autofill.AutofillService
import android.service.autofill.Dataset
import android.service.autofill.Field
import android.service.autofill.FillCallback
import android.service.autofill.FillRequest
import android.service.autofill.FillResponse
import android.service.autofill.Presentations
import android.service.autofill.SaveCallback
import android.service.autofill.SaveInfo
import android.service.autofill.SaveRequest
import android.text.InputType
import android.view.View
import android.view.autofill.AutofillId
import android.view.autofill.AutofillValue
import android.widget.RemoteViews
import com.vulti.engine.AutofillPolicy
import uniffi.vulti_ffi.Credential
import java.util.concurrent.atomic.AtomicInteger

/** What a form looks like to Vulti. */
class FormInfo(
    val packageName: String?,
    val site: String?,
    val usernameIds: List<AutofillId>,
    val passwordIds: List<AutofillId>,
    /** Values typed into the form (for save). */
    val username: String,
    val password: String,
)

object FormParser {
    fun parse(structure: AssistStructure): FormInfo {
        val domains = ArrayList<String>()
        val schemes = ArrayList<String?>()
        val text = ArrayList<AssistStructure.ViewNode>() // username candidates, in order
        val passwords = ArrayList<AssistStructure.ViewNode>()
        val explicitUser = ArrayList<AssistStructure.ViewNode>()

        fun visit(n: AssistStructure.ViewNode) {
            n.webDomain?.let { domains.add(it); schemes.add(n.webScheme) }
            if (n.autofillId != null && n.autofillType == View.AUTOFILL_TYPE_TEXT && n.visibility == View.VISIBLE) {
                when {
                    isPassword(n) -> passwords.add(n)
                    isUsername(n) -> explicitUser.add(n)
                    else -> text.add(n)
                }
            }
            for (i in 0 until n.childCount) visit(n.getChildAt(i))
        }
        for (i in 0 until structure.windowNodeCount) visit(structure.getWindowNodeAt(i).rootViewNode)

        // Username: an explicitly marked field, else the last text field before the first password field.
        val user = explicitUser.firstOrNull() ?: passwords.firstOrNull()?.let { pw ->
            val order = ArrayList<AssistStructure.ViewNode>()
            fun walk(n: AssistStructure.ViewNode) { order.add(n); for (i in 0 until n.childCount) walk(n.getChildAt(i)) }
            for (i in 0 until structure.windowNodeCount) walk(structure.getWindowNodeAt(i).rootViewNode)
            val pwAt = order.indexOf(pw)
            text.lastOrNull { order.indexOf(it) in 0 until pwAt }
        }
        val pkg = structure.activityComponent?.packageName
        return FormInfo(
            packageName = pkg,
            site = AutofillPolicy.site(pkg, domains, schemes),
            usernameIds = listOfNotNull(user?.autofillId),
            passwordIds = passwords.mapNotNull { it.autofillId },
            username = user?.autofillValue?.takeIf { it.isText }?.textValue?.toString() ?: "",
            password = passwords.firstNotNullOfOrNull { n -> n.autofillValue?.takeIf { it.isText }?.textValue?.toString()?.takeIf { it.isNotEmpty() } } ?: "",
        )
    }

    private fun hints(n: AssistStructure.ViewNode): List<String> {
        val out = ArrayList<String>()
        n.autofillHints?.forEach { out.add(it.lowercase()) }
        n.htmlInfo?.attributes?.forEach { a ->
            if (a.first.equals("autocomplete", true) || a.first.equals("type", true) || a.first.equals("name", true)) {
                out.add(a.second.lowercase())
            }
        }
        return out
    }

    private fun isPassword(n: AssistStructure.ViewNode): Boolean {
        val h = hints(n)
        if (h.any { it.contains("password") }) return true
        val variation = n.inputType and InputType.TYPE_MASK_VARIATION
        val cls = n.inputType and InputType.TYPE_MASK_CLASS
        return (cls == InputType.TYPE_CLASS_TEXT && (variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
            variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD || variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)) ||
            (cls == InputType.TYPE_CLASS_NUMBER && variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD)
    }

    private fun isUsername(n: AssistStructure.ViewNode): Boolean {
        val h = hints(n)
        if (h.any { it == View.AUTOFILL_HINT_USERNAME.lowercase() || it == View.AUTOFILL_HINT_EMAIL_ADDRESS.lowercase() || it == "email" || it == "username" }) return true
        val variation = n.inputType and InputType.TYPE_MASK_VARIATION
        return (n.inputType and InputType.TYPE_MASK_CLASS) == InputType.TYPE_CLASS_TEXT &&
            (variation == InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS || variation == InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS)
    }

    fun presentation(packageName: String, text: String): RemoteViews =
        RemoteViews(packageName, android.R.layout.simple_list_item_1).apply { setTextViewText(android.R.id.text1, text) }

    /** One dataset per login: username and password filled together. */
    fun dataset(packageName: String, form: FormInfo, c: Credential): Dataset {
        val rv = presentation(packageName, c.username.ifEmpty { "Vulti" })
        val values = ArrayList<Pair<AutofillId, String>>()
        form.usernameIds.forEach { values.add(it to c.username) }
        form.passwordIds.forEach { values.add(it to c.password) }
        return if (Build.VERSION.SDK_INT >= 33) {
            val b = Dataset.Builder(Presentations.Builder().setMenuPresentation(rv).build())
            values.forEach { (id, v) -> b.setField(id, Field.Builder().setValue(AutofillValue.forText(v)).build()) }
            b.build()
        } else {
            @Suppress("DEPRECATION")
            val b = Dataset.Builder(rv)
            @Suppress("DEPRECATION")
            values.forEach { (id, v) -> b.setValue(id, AutofillValue.forText(v)) }
            b.build()
        }
    }
}

class VultiAutofillService : AutofillService() {
    private val requestCodes = AtomicInteger(1)

    override fun onFillRequest(request: FillRequest, cancellationSignal: CancellationSignal, callback: FillCallback) {
        val structure = request.fillContexts.lastOrNull()?.structure ?: return callback.onSuccess(null)
        val form = FormParser.parse(structure)
        val controller = Controller.get(this)
        if (form.site == null || form.passwordIds.isEmpty()) return callback.onSuccess(null)
        // Fill uses the main vault. Without one there is nothing to offer; while a
        // vault is unlocked a new login can still be saved into it.
        if (!controller.hasMain()) {
            return callback.onSuccess(if (controller.isUnlocked) FillResponse.Builder().setSaveInfo(saveInfo(form)).build() else null)
        }

        val auth = Intent(this, FillActivity::class.java)
        // Mutable: the framework adds EXTRA_ASSIST_STRUCTURE; FillActivity re-reads the site from it.
        val sender = PendingIntent.getActivity(this, requestCodes.getAndIncrement(), auth,
            PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_MUTABLE).intentSender
        val ids = (form.usernameIds + form.passwordIds).toTypedArray()
        val rv = FormParser.presentation(packageName, "Vulti: Get ${form.site}")
        val response = FillResponse.Builder()
        if (Build.VERSION.SDK_INT >= 33) {
            response.setAuthentication(ids, sender, Presentations.Builder().setMenuPresentation(rv).build())
        } else {
            @Suppress("DEPRECATION")
            response.setAuthentication(ids, sender, rv)
        }
        response.setSaveInfo(saveInfo(form))
        callback.onSuccess(response.build())
    }

    private fun saveInfo(form: FormInfo): SaveInfo {
        val type = SaveInfo.SAVE_DATA_TYPE_PASSWORD or (if (form.usernameIds.isEmpty()) 0 else SaveInfo.SAVE_DATA_TYPE_USERNAME)
        return SaveInfo.Builder(type, form.passwordIds.toTypedArray())
            .apply { if (form.usernameIds.isNotEmpty()) setOptionalIds(form.usernameIds.toTypedArray()) }
            .setFlags(SaveInfo.FLAG_SAVE_ON_ALL_VIEWS_INVISIBLE)
            .build()
    }

    override fun onSaveRequest(request: SaveRequest, callback: SaveCallback) {
        val structure = request.fillContexts.lastOrNull()?.structure ?: return callback.onSuccess()
        val form = FormParser.parse(structure)
        val site = form.site
        val controller = Controller.get(this)
        // Unlocked: a normal entry in that vault. Locked: a locked save, which needs a main vault.
        if (site == null || form.password.isEmpty() || !(controller.isUnlocked || controller.hasMain())) return callback.onSuccess()
        val token = SaveHandoff.put(SaveHandoff.Request(site, form.username, form.password))
        val open = Intent(this, MainActivity::class.java).putExtra(EXTRA_SAVE_TOKEN, token)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pi = PendingIntent.getActivity(this, requestCodes.getAndIncrement(), open,
            PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        callback.onSuccess(pi.intentSender)
    }
}
