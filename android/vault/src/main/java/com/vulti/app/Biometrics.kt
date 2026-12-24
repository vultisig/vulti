// BiometricPrompt for every approval: a strong biometric or the device
// credential (PIN / pattern / password). No CryptoObject: the quick key is a
// time-bound key (see QuickKey), so a successful prompt is what authorizes it.
package com.vulti.app

import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity

object Biometrics {
    private const val ALLOWED = BIOMETRIC_STRONG or DEVICE_CREDENTIAL

    /** done(true) only after a successful authentication; done(false) if it cannot run or is cancelled. */
    fun prompt(activity: FragmentActivity, title: String, done: (Boolean) -> Unit) {
        if (BiometricManager.from(activity).canAuthenticate(ALLOWED) != BiometricManager.BIOMETRIC_SUCCESS) {
            done(false)
            return
        }
        val prompt = BiometricPrompt(activity, ContextCompat.getMainExecutor(activity), object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = done(true)
            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) = done(false)
            // onAuthenticationFailed: a finger that did not match; the prompt stays up for another try.
        })
        prompt.authenticate(
            BiometricPrompt.PromptInfo.Builder()
                .setTitle(title)
                .setAllowedAuthenticators(ALLOWED)
                // A face unlock passes without a Confirm tap, as Face ID does on
                // the iPhone; still one fresh check per approval. A fingerprint
                // or the PIN is unchanged.
                .setConfirmationRequired(false)
                .build()
        )
    }
}
