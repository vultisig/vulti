// Who an app is, for Fill in apps (engine/AppLinks.kt): its name as the user
// knows it and its signing certificates, from the package manager.
package com.vulti.app

import android.content.Context
import android.content.pm.PackageManager
import com.vulti.engine.AppCaller
import com.vulti.engine.AutofillPolicy
import java.security.MessageDigest

object AppIdentity {
    /**
     * The app [packageName] (as the system names it, never the app itself), or
     * null: not served as an app. A listed browser is served as a browser or,
     * signed by someone else, not at all.
     */
    fun of(context: Context, packageName: String?): AppCaller? {
        if (packageName == null || packageName == context.packageName) return null
        if (packageName in AutofillPolicy.notApps || packageName in PasskeyOrigins.browsers) return null
        return try {
            val pm = context.packageManager
            val info = pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            val s = info.signingInfo ?: return null
            fun hex(c: android.content.pm.Signature) =
                MessageDigest.getInstance("SHA-256").digest(c.toByteArray()).joinToString("") { "%02x".format(it) }
            val label = info.applicationInfo?.loadLabel(pm)?.toString()?.trim()?.take(40).orEmpty().ifEmpty { packageName }
            if (s.hasMultipleSigners()) AppCaller(packageName, label, s.apkContentsSigners.map(::hex))
            // The history ends with the certificate in use.
            else s.signingCertificateHistory.map(::hex).let { h -> if (h.isEmpty()) null else AppCaller(packageName, label, listOf(h.last()), h.dropLast(1)) }
        } catch (e: Exception) { null }
    }
}
