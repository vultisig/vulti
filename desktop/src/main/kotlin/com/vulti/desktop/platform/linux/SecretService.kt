// The Secret Service (GNOME Keyring, KWallet 5.97+ / Plasma 6's ksecretd,
// KeePassXC, ...) through libsecret, loaded lazily with JNA. Route chosen
// over talking org.freedesktop.secrets with dbus-java directly: libsecret
// does the session negotiation and the prompts for a locked collection
// (unlocking the login keyring), and is installed on practically every
// desktop that runs a Secret Service. Without libsecret-1.so.0 (or without a
// session bus / a running service) this is simply "not available".
//
// Items: schema "org.vulti.Desktop", attributes app=vulti and
// name=<hash of the secret's name> (the keyring UI shows attributes; the
// hash keeps names out of it), label "Vulti". The value is base64 text
// (the portable libsecret password API is text-only), handed over in
// native memory that is zeroed afterwards; libsecret's own copy is freed
// with secret_password_free, which also zeroes it.
//
// Unverified here (written on a Mac): every call in this file.
package com.vulti.desktop.platform.linux

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import com.vulti.desktop.platform.SecretStore
import com.vulti.desktop.platform.common.SecretFiles
import com.vulti.desktop.platform.common.wipe
import java.util.Base64

@Suppress("FunctionName")
internal interface LibSecret : Library {
    fun secret_password_store_sync(schema: Pointer, collection: String?, label: String, password: Pointer, cancellable: Pointer?, error: PointerByReference, vararg attributes: Any?): Int
    fun secret_password_lookup_sync(schema: Pointer, cancellable: Pointer?, error: PointerByReference, vararg attributes: Any?): Pointer?
    fun secret_password_clear_sync(schema: Pointer, cancellable: Pointer?, error: PointerByReference, vararg attributes: Any?): Int
    fun secret_password_free(password: Pointer?)
}

@Suppress("FunctionName")
internal interface GLib : Library {
    fun g_error_free(error: Pointer)
}

internal class SecretServiceError(val code: Int) : Exception("Secret Service error $code")

internal class SecretService private constructor(private val lib: LibSecret, private val glib: GLib) : SecretStore {
    /**
     * SecretSchema (libsecret/secret-schema.h), laid out by hand for LP64:
     *   0   const gchar *name
     *   8   SecretSchemaFlags flags (int) + 4 padding
     *   16  SecretSchemaAttribute attributes[32], each { const gchar *name; int type; } = 16 bytes
     *   528 gint reserved + 4 padding
     *   536 gpointer reserved1..reserved7
     *   592 end
     */
    private val schemaName = Memory(SCHEMA.length + 1L).apply { setString(0, SCHEMA) }
    private val attrApp = Memory(4).apply { setString(0, "app") }
    private val attrName = Memory(5).apply { setString(0, "name") }
    private val schema = Memory(592).apply {
        clear()
        setPointer(0, schemaName)
        setInt(8, 0) // SECRET_SCHEMA_NONE
        setPointer(16, attrApp); setInt(24, 0) // SECRET_SCHEMA_ATTRIBUTE_STRING
        setPointer(32, attrName); setInt(40, 0)
    }

    private fun checkError(err: PointerByReference) {
        val e = err.value ?: return
        // GError { GQuark domain; gint code; gchar *message; }: only the code is kept (the message is not needed and not logged).
        val code = e.getInt(4)
        glib.g_error_free(e)
        throw SecretServiceError(code)
    }

    @Synchronized override fun get(name: String): ByteArray? {
        val err = PointerByReference()
        val p = lib.secret_password_lookup_sync(schema, null, err, "app", APP, "name", hashed(name), null)
        checkError(err)
        if (p == null) return null
        try {
            val text = p.getByteArray(0, strlen(p))
            try { return Base64.getDecoder().decode(text) } finally { text.wipe() }
        } finally {
            lib.secret_password_free(p)
        }
    }

    @Synchronized override fun put(name: String, value: ByteArray) {
        val text = Base64.getEncoder().encode(value)
        val m = Memory(text.size + 1L)
        try {
            m.write(0, text, 0, text.size)
            m.setByte(text.size.toLong(), 0)
            val err = PointerByReference()
            val ok = lib.secret_password_store_sync(schema, null, "Vulti", m, null, err, "app", APP, "name", hashed(name), null)
            checkError(err)
            if (ok == 0) throw SecretServiceError(-1)
        } finally {
            text.wipe()
            m.clear()
        }
    }

    @Synchronized override fun delete(name: String) {
        val err = PointerByReference()
        lib.secret_password_clear_sync(schema, null, err, "app", APP, "name", hashed(name), null)
        checkError(err)
    }

    private fun strlen(p: Pointer): Int {
        var n = 0
        while (p.getByte(n.toLong()) != 0.toByte()) n++
        return n
    }

    private fun hashed(name: String) = SecretFiles.fileName(name).removeSuffix(".bin")

    companion object {
        const val SCHEMA = "org.vulti.Desktop"
        const val APP = "vulti"

        /** The Secret Service if libsecret loads and a lookup succeeds (a service answers), else null. */
        fun open(): SecretService? = try {
            if (System.getenv("DBUS_SESSION_BUS_ADDRESS").isNullOrBlank() && System.getenv("XDG_RUNTIME_DIR").isNullOrBlank()) {
                null
            } else {
                val lib = Native.load("libsecret-1.so.0", LibSecret::class.java)
                val glib = Native.load("libglib-2.0.so.0", GLib::class.java)
                SecretService(lib, glib).also { it.get("probe") }
            }
        } catch (e: Throwable) {
            null
        }
    }
}
