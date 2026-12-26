package ru.gsmbridge.app

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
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
        val ts = System.currentTimeMillis()
        val subId = intent.getIntExtra("subscription", intent.getIntExtra("android.telephony.extra.SUBSCRIPTION_INDEX", -1))
        val slot = DualSimManager(context).getSlotForSubscriptionId(subId)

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
        val validAction = intent.action == Intent.ACTION_BOOT_COMPLETED ||
            intent.action == Intent.ACTION_MY_PACKAGE_REPLACED
        if (!validAction) return
        val cfg = BridgeConfig(context)
        if (cfg.serviceEnabled && cfg.isConfigured()) {
            ServiceWatchdogReceiver.schedule(context)
            val svc = Intent(context, BridgeService::class.java)
            runCatching { ContextCompat.startForegroundService(context, svc) }
        }
    }
}

/**
 * Self-healing watchdog alarm that restarts [BridgeService] if the OS/MIUI kills or crash-loops it
 * while [BridgeConfig.serviceEnabled] is still true. Cancelled only on explicit user stop.
 */
class ServiceWatchdogReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val cfg = BridgeConfig(context)
        if (!cfg.serviceEnabled || !cfg.isConfigured()) {
            cancel(context)
            return
        }
        schedule(context)
        if (!BridgeService.isRunning) {
            runCatching {
                ContextCompat.startForegroundService(context, Intent(context, BridgeService::class.java))
            }
        }
    }

    companion object {
        private const val REQ_WATCHDOG = 4102
        const val DEFAULT_INTERVAL_MS = 120_000L

        private fun pendingIntent(context: Context): PendingIntent {
            val intent = Intent(context, ServiceWatchdogReceiver::class.java)
            return PendingIntent.getBroadcast(
                context,
                REQ_WATCHDOG,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        fun schedule(context: Context, delayMs: Long = DEFAULT_INTERVAL_MS) {
            runCatching {
                val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
                val triggerAt = SystemClock.elapsedRealtime() + delayMs.coerceAtLeast(3_000L)
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pendingIntent(context))
            }
        }

        fun cancel(context: Context) {
            runCatching {
                val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
                am.cancel(pendingIntent(context))
            }
        }
    }
}
