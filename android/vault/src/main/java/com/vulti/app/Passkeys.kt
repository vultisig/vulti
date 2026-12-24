// Passkeys through Android's Credential Manager (Android 14+). The system asks
// the service first, without showing anything: it answers from the list of the
// main vault's passkeys the app keeps in the clear (site, user name, id, never a
// key), so a browser's sign-in sheet can offer them while Vulti is locked. Only
// when the user picks one does PasskeyActivity run: biometrics, then ONE
// quick-store operation, then the signature goes back. Saving a new passkey is
// the locked Add flow. Browsers only (the privileged list in res/raw), like
// autofill: an app's own passkeys need its asset links, which Vulti does not check.
package com.vulti.app

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.CancellationSignal
import android.os.OutcomeReceiver
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.annotation.RequiresApi
import androidx.credentials.CreatePublicKeyCredentialRequest
import androidx.credentials.CreatePublicKeyCredentialResponse
import androidx.credentials.GetCredentialResponse
import androidx.credentials.GetPublicKeyCredentialOption
import androidx.credentials.PublicKeyCredential
import androidx.credentials.exceptions.ClearCredentialException
import androidx.credentials.exceptions.CreateCredentialCancellationException
import androidx.credentials.exceptions.CreateCredentialException
import androidx.credentials.exceptions.CreateCredentialUnknownException
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.GetCredentialUnknownException
import androidx.credentials.exceptions.NoCredentialException
import androidx.credentials.provider.BeginCreateCredentialRequest
import androidx.credentials.provider.BeginCreateCredentialResponse
import androidx.credentials.provider.BeginCreatePublicKeyCredentialRequest
import androidx.credentials.provider.BeginGetCredentialRequest
import androidx.credentials.provider.BeginGetCredentialResponse
import androidx.credentials.provider.BeginGetPublicKeyCredentialOption
import androidx.credentials.provider.CallingAppInfo
import androidx.credentials.provider.CreateEntry
import androidx.credentials.provider.CredentialProviderService
import androidx.credentials.provider.PendingIntentHandler
import androidx.credentials.provider.ProviderClearCredentialStateRequest
import androidx.credentials.provider.PublicKeyCredentialEntry
import androidx.fragment.app.FragmentActivity
import com.vulti.app.ui.NoneFoundDialog
import com.vulti.engine.AutofillPolicy
import com.vulti.engine.NotApprovedException
import com.vulti.engine.PasskeyExistsException
import com.vulti.engine.WebAuthn
import com.vulti.engine.tooManyTries
import uniffi.vulti_ffi.passkeyAssert
import uniffi.vulti_ffi.passkeyRegister
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import com.vulti.engine.tr

/** The browsers whose origins Vulti trusts (Google's list of privileged apps, cut to the browsers Fill allows). */
internal object PasskeyOrigins {
    @Volatile private var allowlist: String? = null

    /** The browsers Fill serves: the listed ones, plus a debug build's test browser (BuildConfig.TEST_BROWSER). */
    val browsers: Set<String> = AutofillPolicy.browsers + listOfNotNull(BuildConfig.TEST_BROWSER.ifEmpty { null })

    private fun allowlist(context: Context): String = allowlist
        ?: context.resources.openRawResource(R.raw.privileged_browsers).use { it.readBytes().toString(Charsets.UTF_8) }
            .let { list ->
                if (BuildConfig.TEST_BROWSER.isEmpty()) list
                else list.replaceFirst("\"apps\": [", "\"apps\": [\n    {\"type\": \"android\", \"info\": {\"package_name\": \"${BuildConfig.TEST_BROWSER}\", " +
                    "\"signatures\": [{\"build\": \"release\", \"cert_fingerprint_sha256\": \"${BuildConfig.TEST_BROWSER_CERT}\"}]}},")
            }.also { allowlist = it }

    /** The web origin a privileged browser vouches for, or null: not a known browser, or not signed by it. */
    fun origin(context: Context, app: CallingAppInfo?): String? = try {
        app?.getOrigin(allowlist(context))?.trimEnd('/')
    } catch (e: Exception) { null }

    /**
     * Whether an installed package is signed as its entry in the list says (for autofill, which
     * gets only a package name). Same check as passkeys: androidx's verifier (every signer when
     * there are several, else the certificate history), here given a placeholder origin to vouch for.
     */
    fun signedAsListed(context: Context, packageName: String?): Boolean = try {
        packageName != null && context.packageManager
            .getPackageInfo(packageName, android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES).signingInfo
            ?.let { CallingAppInfo(packageName, it, "https://verify.invalid").getOrigin(allowlist(context)) } != null
    } catch (e: Exception) { false }
}

@RequiresApi(34)
class VultiCredentialService : CredentialProviderService() {
    private val requestCodes = AtomicInteger(1)

    override fun onBeginGetCredentialRequest(
        request: BeginGetCredentialRequest,
        cancellationSignal: CancellationSignal,
        callback: OutcomeReceiver<BeginGetCredentialResponse, androidx.credentials.exceptions.GetCredentialException>,
    ) {
        val response = BeginGetCredentialResponse.Builder()
        val origin = PasskeyOrigins.origin(this, request.callingAppInfo)
        val listed = if (origin == null) emptyList() else Controller.get(this).passkeyList()
        // Each row says whose vault it is of: picked after another vault came forward, it is refused.
        val mark = Controller.get(this).frontMark()
        for (option in request.beginGetCredentialOptions) {
            if (option !is BeginGetPublicKeyCredentialOption || origin == null) continue
            val rpId = WebAuthn.rpIdOf(option.requestJson) ?: siteHost(origin) ?: continue
            if (!WebAuthn.rpMatchesOrigin(rpId, origin)) continue
            val allow = WebAuthn.allowOf(option.requestJson)
            listed.filter { it.rpId == rpId && (allow.isEmpty() || allow.any { a -> a.contentEquals(it.credentialId) }) }
                .forEach { p ->
                    val open = Intent(this, PasskeyActivity::class.java)
                        .putExtra(PasskeyActivity.EXTRA_CREDENTIAL, WebAuthn.b64url(p.credentialId))
                        .putExtra(PasskeyActivity.EXTRA_MARK, mark)
                    val pi = PendingIntent.getActivity(this, requestCodes.getAndIncrement(), open,
                        PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                    response.addCredentialEntry(PublicKeyCredentialEntry.Builder(this, p.userName.ifEmpty { p.rpId }, pi, option)
                        .setDisplayName(p.rpId).build())
                }
        }
        callback.onResult(response.build())
    }

    override fun onBeginCreateCredentialRequest(
        request: BeginCreateCredentialRequest,
        cancellationSignal: CancellationSignal,
        callback: OutcomeReceiver<BeginCreateCredentialResponse, CreateCredentialException>,
    ) {
        val response = BeginCreateCredentialResponse.Builder()
        val controller = Controller.get(this)
        if (request is BeginCreatePublicKeyCredentialRequest && controller.hasOwnVault() &&
            PasskeyOrigins.origin(this, request.callingAppInfo) != null) {
            val open = Intent(this, PasskeyActivity::class.java)
            val pi = PendingIntent.getActivity(this, requestCodes.getAndIncrement(), open,
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            response.addCreateEntry(CreateEntry.Builder("Vulti", pi).setDescription(tr("Save in Vulti")).build())
        }
        callback.onResult(response.build())
    }

    override fun onClearCredentialStateRequest(
        request: ProviderClearCredentialStateRequest,
        cancellationSignal: CancellationSignal,
        callback: OutcomeReceiver<Void?, ClearCredentialException>,
    ) = callback.onResult(null)

    private fun siteHost(origin: String) = com.vulti.engine.siteToHost(origin)
}

/** A passkey picked or to be saved: one approval, one quick-store step, the answer to the browser. */
@RequiresApi(34)
class PasskeyActivity : FragmentActivity() {
    private val io = Executors.newSingleThreadExecutor()
    /** This run: it belongs to the vault in front when it began (as FillActivity's). */
    private lateinit var flow: com.vulti.engine.OutsideFlow

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        flow = Controller.get(this).beginOutside()
        if (!BuildConfig.DEBUG) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setResult(RESULT_CANCELED)
        if (savedInstanceState != null) { finish(); return }
        val controller = Controller.get(this)
        val create = PendingIntentHandler.retrieveProviderCreateCredentialRequest(intent)
        val get = if (create == null) PendingIntentHandler.retrieveProviderGetCredentialRequest(intent) else null
        window.decorView.post {
            when {
                create != null -> {
                    val req = create.callingRequest as? CreatePublicKeyCredentialRequest
                    val origin = PasskeyOrigins.origin(this, create.callingAppInfo)
                    if (req == null || origin == null) return@post failCreate()
                    save(controller, req, origin)
                }
                get != null -> {
                    val option = get.credentialOptions.filterIsInstance<GetPublicKeyCredentialOption>().firstOrNull()
                    val origin = PasskeyOrigins.origin(this, get.callingAppInfo)
                    val picked = intent.getStringExtra(EXTRA_CREDENTIAL)
                    if (option == null || origin == null || picked == null) return@post failGet()
                    // The row was listed for another vault than the one in front now: not signed in with.
                    if (!controller.isOf(flow, intent.getStringExtra(EXTRA_MARK))) return@post failGet()
                    signIn(controller, option, origin, WebAuthn.unb64url(picked))
                }
                else -> finish()
            }
        }
    }

    private fun save(controller: Controller, req: CreatePublicKeyCredentialRequest, origin: String) {
        val c = try { WebAuthn.parseCreate(req.requestJson, origin) } catch (e: Exception) { return failCreate() }
        if (!c.es256 || !WebAuthn.rpMatchesOrigin(c.rpId, origin)) return failCreate()
        Biometrics.prompt(this, tr("Save a passkey for {0}", c.rpId)) { ok ->
            if (!ok) return@prompt cancelCreate()
            if (flow.gone) return@prompt failCreate()
            flow.quick.approved()
            io.execute {
                val answer = try {
                    val pk = flow.quick.createPasskey(c.rpId, c.userName, c.userHandle, c.excluded, controller.passkeyTarget(flow))
                    val (json, hash) = WebAuthn.clientData("webauthn.create", c.challenge, origin, req.clientDataHash)
                    WebAuthn.registrationJson(passkeyRegister(pk, hash), json)
                } catch (e: PasskeyExistsException) {
                    runOnUiThread { setContent { NoneFoundDialog(onDone = ::cancelCreate, title = tr("Already saved in Vulti")) } }
                    return@execute
                } catch (e: Exception) { null }
                runOnUiThread {
                    if (answer == null || flow.gone) return@runOnUiThread failCreate()
                    val result = Intent()
                    PendingIntentHandler.setCreateCredentialResponse(result, CreatePublicKeyCredentialResponse(answer))
                    setResult(RESULT_OK, result)
                    finish()
                }
            }
        }
    }

    private fun signIn(controller: Controller, option: GetPublicKeyCredentialOption, origin: String, picked: ByteArray) {
        val g = try { WebAuthn.parseGet(option.requestJson, origin) } catch (e: Exception) { return failGet() }
        if (!WebAuthn.rpMatchesOrigin(g.rpId, origin)) return failGet()
        if (g.allow.isNotEmpty() && g.allow.none { it.contentEquals(picked) }) return failGet()
        // Refused before the user check: too many lookups lately.
        val wait = flow.quick.waitSeconds()
        if (wait > 0) { setContent { NoneFoundDialog(onDone = ::cancelGet, title = tooManyTries(wait)) }; return }
        Biometrics.prompt(this, tr("Sign in to {0}", g.rpId)) { ok ->
            if (!ok) return@prompt cancelGet()
            if (flow.gone) return@prompt failGet()
            flow.quick.approved()
            io.execute {
                // While unlocked with a stale quick store, this approval also brings it up to date.
                try { if (flow.quick.isDirty) flow.quick.rebuildIfApproved() } catch (_: Exception) {}
                val answer = try {
                    flow.quick.passkeys(g.rpId, listOf(picked)).firstOrNull()?.let { pk ->
                        val (json, hash) = WebAuthn.clientData("webauthn.get", g.challenge, origin, option.clientDataHash)
                        WebAuthn.assertionJson(passkeyAssert(pk, hash), json)
                    }
                } catch (e: NotApprovedException) { null } catch (e: Exception) { null }
                runOnUiThread {
                    if (answer == null || flow.gone) return@runOnUiThread setContent { NoneFoundDialog(onDone = ::failGet) }
                    val result = Intent()
                    PendingIntentHandler.setGetCredentialResponse(result, GetCredentialResponse(PublicKeyCredential(answer)))
                    setResult(RESULT_OK, result)
                    finish()
                }
            }
        }
    }

    private fun answerCreate(e: CreateCredentialException) {
        val result = Intent()
        PendingIntentHandler.setCreateCredentialException(result, e)
        setResult(RESULT_OK, result)
        finish()
    }

    private fun answerGet(e: GetCredentialException) {
        val result = Intent()
        PendingIntentHandler.setGetCredentialException(result, e)
        setResult(RESULT_OK, result)
        finish()
    }

    private fun failCreate() = answerCreate(CreateCredentialUnknownException("not saved"))
    private fun cancelCreate() = answerCreate(CreateCredentialCancellationException())
    private fun failGet() = answerGet(NoCredentialException())
    private fun cancelGet() = answerGet(GetCredentialCancellationException())


    override fun onStart() { super.onStart(); flow.shown() }
    override fun onStop() { flow.hidden(); super.onStop() }

    override fun onDestroy() {
        flow.end()
        io.shutdown()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_CREDENTIAL = "com.vulti.passkey.credential"
        /** The mark of the vault the row was listed from. */
        const val EXTRA_MARK = "com.vulti.passkey.mark"
    }
}
