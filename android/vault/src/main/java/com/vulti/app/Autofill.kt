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
import com.vulti.engine.AppCaller
import com.vulti.engine.AppLinks
import com.vulti.engine.AutofillPolicy
import uniffi.vulti_ffi.Credential
import uniffi.vulti_ffi.totpCode
import java.util.concurrent.atomic.AtomicInteger
import com.vulti.engine.tr

/** What a form looks like to Vulti. */
class FormInfo(
    val packageName: String?,
    val site: String?,
    val usernameIds: List<AutofillId>,
    val passwordIds: List<AutofillId>,
    /** One-time-code fields (2FA step): filled with the current TOTP code. */
    val otpIds: List<AutofillId> = emptyList(),
    /** A row of one-character boxes, in page order: one digit of the code each. */
    val otpBoxes: List<AutofillId> = emptyList(),
    /** Values typed into the form (for save). */
    val username: String,
    val password: String,
    /** Payment-card fields (SPEC 6.24): filled only while unlocked. */
    val cards: CardFields = CardFields(emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList()),
    /** The form is an app's, not a browser's ([site] is null then): its login is found by AppLinks. */
    val app: AppCaller? = null,
    /** The site whose page [app] shows; null: the app's own fields. */
    val appPage: String? = null,
    /** The app itself marked the username field as one. */
    private val userHinted: Boolean = false,
) {
    /** An app no site is linked to is offered a login on a sign-in form only: many apps have an email or a code box. */
    val appSignIn: Boolean get() = app != null && (passwordIds.isNotEmpty() || (userHinted && usernameIds.isNotEmpty()))

    /** The fields a code goes in. */
    val codeIds: List<AutofillId> get() = otpIds + otpBoxes
}

object FormParser {
    fun parse(context: android.content.Context, structure: AssistStructure): FormInfo {
        val domains = ArrayList<String>()
        val schemes = ArrayList<String?>()
        val text = ArrayList<AssistStructure.ViewNode>() // username candidates, in order
        val passwords = ArrayList<AssistStructure.ViewNode>()
        val explicitUser = ArrayList<AssistStructure.ViewNode>()
        val otps = ArrayList<AssistStructure.ViewNode>()
        val card = CardForm.Kind.entries.associateWith { ArrayList<AssistStructure.ViewNode>() }
        // The page each field is on: the nearest view around it that names one.
        val places = HashMap<AutofillId, AutofillPolicy.FieldPlace>()

        fun visit(n: AssistStructure.ViewNode, outerDomain: String?, outerScheme: String?) {
            n.webDomain?.let { domains.add(it); schemes.add(n.webScheme) }
            val named = !n.webDomain.isNullOrBlank()
            val domain = if (named) n.webDomain else outerDomain
            val scheme = if (named) n.webScheme else outerScheme
            n.autofillId?.let { places[it] = AutofillPolicy.FieldPlace(domain, scheme, web = n.htmlInfo != null) }
            // Card fields first, of any type (month and year are often lists):
            // a CVV field's name ("securityCode") reads like a code field.
            val ck = if (n.autofillId != null && n.visibility == View.VISIBLE) CardForm.kind(n) else null
            if (ck != null) {
                card.getValue(ck).add(n)
            } else if (n.autofillId != null && n.autofillType == View.AUTOFILL_TYPE_TEXT && n.visibility == View.VISIBLE) {
                when {
                    isOtp(n) -> otps.add(n)
                    isPassword(n) -> passwords.add(n)
                    isUsername(n) -> explicitUser.add(n)
                    else -> text.add(n)
                }
            }
            for (i in 0 until n.childCount) visit(n.getChildAt(i), domain, scheme)
        }
        for (i in 0 until structure.windowNodeCount) visit(structure.getWindowNodeAt(i).rootViewNode, null, null)

        // A row of one-character boxes: a code, one digit each (not a username).
        val boxes = AutofillPolicy.codeBoxes(text.map(::maxLength)).map { text[it] }
        text.removeAll(boxes.toSet())
        // Username: an explicitly marked field, else the last text field before the first password field;
        // with no password or code box (a username-first step), a text field whose words say so.
        val user = explicitUser.firstOrNull() ?: if (passwords.isEmpty() && otps.isEmpty() && boxes.isEmpty())
            text.firstOrNull { AutofillPolicy.userField(words(it)) } else passwords.firstOrNull()?.let { pw ->
            val order = ArrayList<AssistStructure.ViewNode>()
            fun walk(n: AssistStructure.ViewNode) { order.add(n); for (i in 0 until n.childCount) walk(n.getChildAt(i)) }
            for (i in 0 until structure.windowNodeCount) walk(structure.getWindowNodeAt(i).rootViewNode)
            val pwAt = order.indexOf(pw)
            text.lastOrNull { order.indexOf(it) in 0 until pwAt }
        }
        val pkg = structure.activityComponent?.packageName
        val fields = (listOfNotNull(user) + passwords + otps + boxes).mapNotNull { it.autofillId }
        val page = AutofillPolicy.appPage(fields.mapNotNull { places[it] })
        val app = if (page == null) null else AppIdentity.of(context, pkg)
        return FormInfo(
            packageName = pkg,
            site = AutofillPolicy.site(pkg, pkg in PasskeyOrigins.browsers && PasskeyOrigins.signedAsListed(context, pkg), domains, schemes,
                PasskeyOrigins.browsers),
            usernameIds = listOfNotNull(user?.autofillId),
            passwordIds = passwords.mapNotNull { it.autofillId },
            otpIds = otps.mapNotNull { it.autofillId },
            otpBoxes = boxes.mapNotNull { it.autofillId },
            username = user?.autofillValue?.takeIf { it.isText }?.textValue?.toString() ?: "",
            password = passwords.firstNotNullOfOrNull { n -> n.autofillValue?.takeIf { it.isText }?.textValue?.toString()?.takeIf { it.isNotEmpty() } } ?: "",
            cards = CardFields(card.getValue(CardForm.Kind.NUMBER), card.getValue(CardForm.Kind.EXPIRY), card.getValue(CardForm.Kind.MONTH),
                card.getValue(CardForm.Kind.YEAR), card.getValue(CardForm.Kind.CVV), card.getValue(CardForm.Kind.HOLDER)),
            app = app,
            appPage = if (app == null) null else page?.site,
            userHinted = user?.autofillHints?.isNotEmpty() == true,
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

    /** A field's name, id and the browser's label for it (Chromium sends "label"), lowercase. */
    private fun words(n: AssistStructure.ViewNode): String {
        val out = ArrayList<String>()
        n.idEntry?.let { out.add(it) }
        n.hint?.let { out.add(it.toString()) }
        n.htmlInfo?.attributes?.forEach { a ->
            if (a.first.equals("id", true) || a.first.equals("name", true) || a.first.equals("label", true)) out.add(a.second)
        }
        return out.joinToString(" ").lowercase()
    }

    /** The field's maxlength (-1: none). */
    private fun maxLength(n: AssistStructure.ViewNode): Int =
        n.htmlInfo?.attributes?.firstOrNull { it.first.equals("maxlength", true) }?.second?.toIntOrNull()
            ?: n.maxTextLength.takeIf { it > 0 } ?: -1

    /**
     * A one-time-code field: the platform hints, autocomplete="one-time-code",
     * or a name, id or label that says so (AutofillPolicy.codeField). Checked
     * before password: some sites mark the code field as a password field.
     */
    private fun isOtp(n: AssistStructure.ViewNode): Boolean {
        // androidx HintConstants AUTOFILL_HINT_2FA_APP_OTP / _SMS_OTP
        val strong = listOf("2faAppOTPCode", "smsOTPCode", "one-time-code", "otp")
            .map { it.lowercase() }
        val h = hints(n)
        if (h.any { it in strong }) return true
        val max = maxLength(n)
        val short = max in 4..10 || "tel" in h || "number" in h
        return AutofillPolicy.codeField(words(n), short)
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

    /** A row of the autofill list; [recent] puts the Recent clock at its end. */
    fun presentation(packageName: String, text: String, recent: Boolean = false): RemoteViews =
        RemoteViews(packageName, android.R.layout.simple_list_item_1).apply {
            setTextViewText(android.R.id.text1, text)
            if (recent) {
                setTextViewCompoundDrawablesRelative(android.R.id.text1, 0, 0, com.vulti.app.R.drawable.ic_recent, 0)
                setContentDescription(android.R.id.text1, tr("{0}, recent", text))
            }
        }

    /**
     * One dataset per login: username, password and (on a code field) the
     * current one-time code, computed now so it is as fresh as it can be.
     * Null when the login has nothing for this form's fields.
     */
    /** [code]: the code to fill, when it came from another device (Send code); else the login's own, now. */
    fun dataset(packageName: String, form: FormInfo, c: Credential, nowSeconds: Long = System.currentTimeMillis() / 1000,
                code: String? = null): Dataset? {
        val code = code ?: c.totp?.let { t -> runCatching { totpCode(t, nowSeconds.toULong()).code }.getOrNull() }
        val values = ArrayList<Pair<AutofillId, String>>()
        if (c.password.isNotEmpty()) {
            form.usernameIds.forEach { values.add(it to c.username) }
            form.passwordIds.forEach { values.add(it to c.password) }
        }
        if (code != null) form.otpIds.forEach { values.add(it to code) }
        if (code != null && code.length == form.otpBoxes.size) form.otpBoxes.forEachIndexed { i, id -> values.add(id to code[i].toString()) }
        if (values.isEmpty()) return null
        val onlyCode = values.all { (id, _) -> id in form.codeIds }
        val label = c.username.ifEmpty { c.totp?.account?.ifEmpty { c.totp?.issuer } ?: "" }.ifEmpty { "Vulti" }
        val rv = presentation(packageName, if (onlyCode) tr("One-time code: {0}", label) else label, recent = c.recent)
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
        val form = FormParser.parse(this, structure)
        val controller = Controller.get(this)
        // A card form: offered only while a vault is unlocked (FillActivity re-checks after biometrics).
        if (form.cards.isCardForm && form.passwordIds.isEmpty()) {
            val v = controller.vault
            if (v == null || v.isDecoy || CardForm.cards(v.contents.entries).isEmpty()) return callback.onSuccess(null)
            val sender = PendingIntent.getActivity(this, requestCodes.getAndIncrement(),
                Intent(this, FillActivity::class.java).putExtra(FillActivity.EXTRA_CARDS, true),
                PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_MUTABLE).intentSender
            val rv = FormParser.presentation(packageName, tr("Vulti: fill a card"))
            val response = FillResponse.Builder()
            val ids = form.cards.ids.toTypedArray()
            if (Build.VERSION.SDK_INT >= 33) response.setAuthentication(ids, sender, Presentations.Builder().setMenuPresentation(rv).build())
            else @Suppress("DEPRECATION") response.setAuthentication(ids, sender, rv)
            return callback.onSuccess(response.build())
        }
        // A username alone (a username-first step) is offered too: an empty answer
        // there and Chrome does not ask again on the password step in the same tab.
        val app = form.app
        val served = form.site != null || (app != null && (form.appSignIn || controller.outsideOnce.appSiteKnown(app, form.appPage) != null))
        if (!served || (form.passwordIds.isEmpty() && form.codeIds.isEmpty() && form.usernameIds.isEmpty())) return callback.onSuccess(null)
        // Fill uses the main vault. Without one there is nothing to offer; while a
        // vault is unlocked a new login can still be saved into it.
        if (!controller.hasVault()) {
            val save = saveInfo(form)
            return callback.onSuccess(if (controller.isUnlocked && save != null) FillResponse.Builder().setSaveInfo(save).build() else null)
        }

        val auth = Intent(this, FillActivity::class.java)
        // Mutable: the framework adds EXTRA_ASSIST_STRUCTURE; FillActivity re-reads the site from it.
        val sender = PendingIntent.getActivity(this, requestCodes.getAndIncrement(), auth,
            PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_MUTABLE).intentSender
        val ids = (form.usernameIds + form.passwordIds + form.codeIds).toTypedArray()
        val codeOnly = form.passwordIds.isEmpty() && form.usernameIds.isEmpty()
        val name = form.site ?: form.appPage ?: app?.label
        val rv = FormParser.presentation(packageName, if (codeOnly) tr("Vulti: code for {0}", name) else tr("Vulti: Get {0}", name))
        val response = FillResponse.Builder()
        if (Build.VERSION.SDK_INT >= 33) {
            response.setAuthentication(ids, sender, Presentations.Builder().setMenuPresentation(rv).build())
        } else {
            @Suppress("DEPRECATION")
            response.setAuthentication(ids, sender, rv)
        }
        saveInfo(form)?.let { response.setSaveInfo(it) }
        callback.onSuccess(response.build())
    }

    /** Null on a code-only form: there is no password to save. */
    private fun saveInfo(form: FormInfo): SaveInfo? {
        if (form.passwordIds.isEmpty()) return null
        val type = SaveInfo.SAVE_DATA_TYPE_PASSWORD or (if (form.usernameIds.isEmpty()) 0 else SaveInfo.SAVE_DATA_TYPE_USERNAME)
        return SaveInfo.Builder(type, form.passwordIds.toTypedArray())
            .apply { if (form.usernameIds.isNotEmpty()) setOptionalIds(form.usernameIds.toTypedArray()) }
            .setFlags(SaveInfo.FLAG_SAVE_ON_ALL_VIEWS_INVISIBLE)
            .build()
    }

    override fun onSaveRequest(request: SaveRequest, callback: SaveCallback) {
        val structure = request.fillContexts.lastOrNull()?.structure ?: return callback.onSuccess()
        val form = FormParser.parse(this, structure)
        val controller = Controller.get(this)
        // From an app: the site it is linked to, else a guess from its name, for the user to check in the form.
        val site = form.site ?: form.app?.let { form.appPage ?: controller.outsideOnce.appSiteKnown(it, null) ?: AppLinks.siteGuess(it.packageName) }
        // Unlocked: a normal entry in that vault. Locked: a locked save, which needs a main vault.
        if (site == null || form.password.isEmpty() || !(controller.isUnlocked || controller.hasVault())) return callback.onSuccess()
        val token = SaveHandoff.put(SaveHandoff.Request(site, form.username, form.password))
        val open = Intent(this, MainActivity::class.java).putExtra(EXTRA_SAVE_TOKEN, token)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pi = PendingIntent.getActivity(this, requestCodes.getAndIncrement(), open,
            PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        callback.onSuccess(pi.intentSender)
    }
}
