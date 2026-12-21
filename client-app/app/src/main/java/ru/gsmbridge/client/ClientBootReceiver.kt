package ru.gsmbridge.client

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

class ClientBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val prefs = ClientPrefs(context)
        if (prefs.clientEnabled && prefs.isConfigured()) {
            runCatching {
                ContextCompat.startForegroundService(context, Intent(context, ClientService::class.java))
            }
        }
    }
}
