package ru.gsmbridge.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Telephony
import androidx.core.content.ContextCompat

class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        if (!BridgeConfig(context).serviceEnabled) return
        val msgs = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        if (msgs.isEmpty()) return

        val address = msgs[0].displayOriginatingAddress ?: ""
        val body = msgs.joinToString("") { it.displayMessageBody ?: "" }
        val ts = msgs[0].timestampMillis
        val subId = intent.getIntExtra("subscription", intent.getIntExtra("android.telephony.extra.SUBSCRIPTION_INDEX", -1))
        val slot = if (subId >= 0) DualSimManager(context).getSlotForSubscriptionId(subId) else 0

        val svcIntent = Intent(context, BridgeService::class.java).apply {
            action = BridgeService.ACTION_SMS_INCOMING
            putExtra("address", address)
            putExtra("body", body)
            putExtra("ts", ts)
            putExtra("sim_slot", slot)
            putExtra("sub_id", subId)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.startForegroundService(context, svcIntent)
            } else {
                context.startService(svcIntent)
            }
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val cfg = BridgeConfig(context)
        if (cfg.serviceEnabled && cfg.isConfigured()) {
            val svc = Intent(context, BridgeService::class.java)
            ContextCompat.startForegroundService(context, svc)
        }
    }
}
