package ru.gsmbridge.client

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/** Unified 1-step biometric/PIN authentication helper with lock-less confirmation dialog fallback. */
internal object DeviceAuthHelper {

    fun authenticate(
        activity: Activity,
        title: String,
        subtitle: String,
        confirmDialogIfNoLock: Boolean = true,
        positiveLabel: String? = null,
        onSuccess: () -> Unit,
        onCancel: (CharSequence?) -> Unit = {}
    ): CancellationSignal? {
        if (activity.isFinishing || activity.isDestroyed) return null
        val km = activity.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (km?.isDeviceSecure != true) {
            if (!confirmDialogIfNoLock) {
                onSuccess()
                return null
            }
            val signal = CancellationSignal()
            var resolved = false
            val dlg = MaterialAlertDialogBuilder(activity)
                .setTitle(title)
                .setMessage(subtitle)
                .setPositiveButton(positiveLabel ?: title) { _, _ ->
                    if (!resolved) {
                        resolved = true
                        onSuccess()
                    }
                }
                .setNegativeButton(R.string.btn_cancel) { _, _ ->
                    if (!resolved) {
                        resolved = true
                        onCancel(null)
                    }
                }
                .setOnCancelListener {
                    if (!resolved) {
                        resolved = true
                        onCancel(null)
                    }
                }
                .show()
            signal.setOnCancelListener {
                resolved = true
                if (dlg.isShowing) dlg.dismiss()
            }
            return signal
        }

        val prompt = try {
            val b = BiometricPrompt.Builder(activity)
                .setTitle(title)
                .setSubtitle(subtitle)
            if (Build.VERSION.SDK_INT >= 30) {
                b.setAllowedAuthenticators(
                    BiometricManager.Authenticators.BIOMETRIC_WEAK or
                        BiometricManager.Authenticators.DEVICE_CREDENTIAL
                )
            } else {
                @Suppress("DEPRECATION")
                b.setDeviceCredentialAllowed(true)
            }
            b.build()
        } catch (_: Throwable) {
            onCancel(null)
            return null
        }

        val signal = CancellationSignal()
        try {
            prompt.authenticate(
                signal,
                activity.mainExecutor,
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                        if (activity.isFinishing || activity.isDestroyed) return
                        onSuccess()
                    }

                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                        if (signal.isCanceled || activity.isFinishing || activity.isDestroyed) return
                        onCancel(errString)
                    }
                }
            )
        } catch (_: Throwable) {
            onCancel(null)
            return null
        }
        return signal
    }
}
