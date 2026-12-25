// What a browser sends through Android's Credential Manager for a passkey, and
// what goes back (docs/SPEC.md 6.14): the WebAuthn JSON, read and written here
// so the provider only moves bytes. Plain Kotlin, tested on the JVM.
package com.vulti.engine

import uniffi.vulti_ffi.*
import java.util.Base64

object WebAuthn {
    /** ES256, the only algorithm Vulti makes keys for. */
    const val ES256 = -7

    fun b64url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    fun unb64url(text: String): ByteArray = try {
        Base64.getUrlDecoder().decode(text.trimEnd('='))
    } catch (e: IllegalArgumentException) {
        throw ProtocolException("bad base64url")
    }

    /**
     * The site [rpId] may be used from [origin]: an https origin whose host is
     * the rpId or a subdomain of it, and the rpId is a site of its own (not a
     * public suffix such as "co.uk").
     */
    fun rpMatchesOrigin(rpId: String, origin: String): Boolean {
        val rp = rpId.lowercase()
        if (!origin.startsWith("https://")) return false
        val host = siteToHost(origin) ?: return false
        val site = browserSite(rp) ?: return false
        if (browserSite(host) != site) return false
        return host == rp || host.endsWith(".$rp")
    }

    /**
     * The site of [host] as a browser tells it, by the Public Suffix List alone: okta.com for acme.okta.com, whose
     * [siteKey] is the customer's own name (the core's SHARED_HOSTING). It is the longest end of [host] that
     * "www." adds nothing to. A name with none (an address, a public suffix) is its [siteKey].
     */
    private fun browserSite(host: String): String? {
        val whole = siteKey(host) ?: return null
        return generateSequence(host) { it.substringAfter('.', "").ifEmpty { null } }.firstOrNull { siteKey("www.$it") == it } ?: whole
    }

    /** The host of an https origin, for a request that names no rpId. */
    private fun originHost(origin: String): String? = if (origin.startsWith("https://")) siteToHost(origin) else null

    class Create(
        val rpId: String,
        val userHandle: ByteArray,
        val userName: String,
        val challenge: ByteArray,
        val excluded: List<ByteArray>,
        /** The site accepts an ES256 key. */
        val es256: Boolean,
    )

    class Get(val rpId: String, val challenge: ByteArray, val allow: List<ByteArray>)

    private fun ids(list: Any?): List<ByteArray> = (list as? List<*>).orEmpty().mapNotNull { d ->
        ((d as? Map<*, *>)?.get("id") as? String)?.let { unb64url(it) }
    }

    /** `navigator.credentials.create()`'s options as JSON, from [origin]. */
    fun parseCreate(json: String, origin: String): Create {
        val o = Json.parseObject(json)
        val rp = o["rp"] as? Map<*, *>
        val rpId = ((rp?.get("id") as? String) ?: originHost(origin) ?: throw ProtocolException("no rp")).lowercase()
        val user = o["user"] as? Map<*, *> ?: throw ProtocolException("no user")
        val handle = unb64url(user["id"] as? String ?: throw ProtocolException("no user id"))
        if (handle.isEmpty() || handle.size > 64) throw ProtocolException("bad user id")
        val name = (user["name"] as? String)?.takeIf { it.isNotBlank() } ?: (user["displayName"] as? String).orEmpty()
        val params = (o["pubKeyCredParams"] as? List<*>).orEmpty()
        // No parameters means the defaults, which include ES256.
        val es256 = params.isEmpty() || params.any { p ->
            (p as? Map<*, *>)?.let { (it["type"] ?: "public-key") == "public-key" && (it["alg"] as? Number)?.toInt() == ES256 } == true
        }
        return Create(rpId, handle, name, unb64url(o["challenge"] as? String ?: throw ProtocolException("no challenge")),
            ids(o["excludeCredentials"]), es256)
    }

    /** `navigator.credentials.get()`'s options as JSON, from [origin]. */
    fun parseGet(json: String, origin: String): Get {
        val o = Json.parseObject(json)
        val rpId = ((o["rpId"] as? String) ?: originHost(origin) ?: throw ProtocolException("no rp")).lowercase()
        return Get(rpId, unb64url(o["challenge"] as? String ?: throw ProtocolException("no challenge")), ids(o["allowCredentials"]))
    }

    /** Only the rpId of a get request, for the list shown before any approval; null if it has none to read. */
    fun rpIdOf(json: String): String? = try {
        (Json.parseObject(json)["rpId"] as? String)?.lowercase()
    } catch (e: Exception) { null }

    /** Only the allowed ids of a get request (empty = any). */
    fun allowOf(json: String): List<ByteArray> = try {
        ids(Json.parseObject(json)["allowCredentials"])
    } catch (e: Exception) { emptyList() }

    /** The PublicKeyCredential a create() resolves to, as JSON. */
    fun registrationJson(r: PasskeyRegistration, clientDataJson: ByteArray): String = Json.write(mapOf(
        "id" to b64url(r.credentialId),
        "rawId" to b64url(r.credentialId),
        "type" to "public-key",
        "authenticatorAttachment" to "platform",
        "response" to mapOf(
            "clientDataJSON" to b64url(clientDataJson),
            "attestationObject" to b64url(r.attestationObject),
            "authenticatorData" to b64url(r.authenticatorData),
            "publicKey" to b64url(r.publicKeySpki),
            "publicKeyAlgorithm" to ES256,
            "transports" to listOf("hybrid", "internal"),
        ),
        "clientExtensionResults" to mapOf("credProps" to mapOf("rk" to true)),
    ))

    /** The PublicKeyCredential a get() resolves to, as JSON. */
    fun assertionJson(a: PasskeyAssertion, clientDataJson: ByteArray): String = Json.write(mapOf(
        "id" to b64url(a.credentialId),
        "rawId" to b64url(a.credentialId),
        "type" to "public-key",
        "authenticatorAttachment" to "platform",
        "response" to mapOf(
            "clientDataJSON" to b64url(clientDataJson),
            "authenticatorData" to b64url(a.authenticatorData),
            "signature" to b64url(a.signature),
            "userHandle" to b64url(a.userHandle),
        ),
        "clientExtensionResults" to emptyMap<String, Any>(),
    ))

    /**
     * clientDataJSON for [origin], and the hash to sign: the browser's own
     * hash when it sent one (it then uses its own clientDataJSON), otherwise
     * the hash of this one.
     */
    fun clientData(kind: String, challenge: ByteArray, origin: String, browserHash: ByteArray?): Pair<ByteArray, ByteArray> {
        val json = passkeyClientDataJson(kind, challenge, origin).toByteArray()
        val hash = browserHash?.takeIf { it.size == 32 } ?: java.security.MessageDigest.getInstance("SHA-256").digest(json)
        return json to hash
    }
}
