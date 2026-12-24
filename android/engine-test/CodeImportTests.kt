// Importing one-time codes (docs/APP-UI.md "Importing one-time codes"): the
// core's Google Authenticator transfer decode, the Aegis / 2FAS / otpauth
// export parse and placement, all through the bindings, and the app's own
// CodeImport gather (several transfer codes in a row, repeats ignored) and
// resolve (each code onto its login or a new one). Pure; no network, no device.
import com.vulti.engine.*
import uniffi.vulti_ffi.*

private const val TRANSFER =
    "otpauth-migration://offline?data=CjUKCkhlbGxvId6tvu8SF0dpdEh1YjpvY3RvQGV4YW1wbGUuY29tGgZHaXRIdWIgASgBMAI4AAopChQxMjM0NTY3ODkwMTIzNDU2Nzg5MBIHQmFuazpqbxoAIAIoAjACOAAKLQoOY291bnRlci1zZWNyZXQSCk9sZCBWUE46bWUaB09sZCBWUE4gASgBMAE4BxABGAIgACiSIQ%3D%3D"

fun codeImportTest() {
    // ---- the core's Google transfer decode, through the bindings ----
    check(isCodeTransfer(TRANSFER) && !isCodeTransfer("otpauth://totp/x"), "transfer: a migration URI is recognised, a plain otpauth one isn't")
    val c = parseCodeTransfer(TRANSFER)
    check(c.codes.size == 2 && c.batchSize == 2u && c.batchId == 4242u, "transfer: two codes, batch 1 of 2, id 4242")
    check(c.codes[0].issuer == "GitHub" && c.codes[0].secret == "JBSWY3DPEHPK3PXP", "transfer: the first code's issuer and base32 secret")
    check(c.skipped.size == 1 && c.skipped[0].reason == CodeSkipReason.COUNTER, "transfer: the HOTP code is skipped as counter-based")

    // ---- an Aegis plain export, and placement onto a matching login ----
    val aegis = ("{\"version\":1,\"header\":{\"slots\":null,\"params\":null},\"db\":{\"version\":3,\"entries\":[" +
        "{\"type\":\"totp\",\"name\":\"octo@example.com\",\"issuer\":\"GitHub\",\"info\":{\"secret\":\"JBSWY3DPEHPK3PXP\",\"algo\":\"SHA1\",\"digits\":6,\"period\":30}}]}}").toByteArray()
    val aegisCodes = parseCodeExport(aegis).codes
    check(aegisCodes.size == 1 && aegisCodes[0].issuer == "GitHub", "aegis: the one entry reads as a GitHub code")
    check(throws<VultiException> { parseCodeExport("{\"services\":[],\"reference\":\"x\"}".toByteArray()) },
        "export: a file that is no code export is refused")
    val gh = PasswordImport.newEntry("github.com", "octo@example.com", "p")
    check(planCodeImport(listOf(gh), aegisCodes).first() == CodePlacement.Attach(gh.id), "placement: a GitHub code lands on github.com")

    // ---- the app's gather: several transfer codes in a row, repeats ignored ----
    var g = CodeImport.scan(CodeImport.Gathered(), TRANSFER)!!
    check(g.codes.size == 2, "gather: the first scan takes both time-based codes")
    g = CodeImport.scan(g, TRANSFER)!!
    check(g.codes.size == 2, "gather: scanning the same QR again adds nothing")
    check(g.batchIncomplete, "gather: batch 1 of 2 is still waiting for the other QR")
    check(CodeImport.scan(g, "not a code") == null, "gather: a QR that holds no code is rejected")

    // ---- the app's resolve: match to a login, else a new one ----
    val actions = CodeImport.resolve(listOf(gh), g.codes)
    check(actions.attach.map { it.first.id } == listOf(gh.id) && actions.attach[0].second.secret == "JBSWY3DPEHPK3PXP",
        "resolve: the GitHub code attaches to its login")
    check(actions.newLogins.size == 1, "resolve: the Bank code becomes a new login")
}
