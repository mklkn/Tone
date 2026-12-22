package ru.gsmbridge.client

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat

/** Owns all Tone Client notification channels, builders, and cancellation helpers. */
internal object ClientNotifications {
    const val CHANNEL_SERVICE = "gsm_client_svc"
    const val CHANNEL_CALL = "gsm_client_call"
    const val CHANNEL_SMS = "gsm_client_sms"
    const val CHANNEL_ALERTS = "gsm_client_alerts"

    const val NOTIF_SVC = 2001
    const val NOTIF_CALL = 2002
    const val NOTIF_ALERT_OFFLINE = 2003
    const val NOTIF_ALERT_BATTERY = 2004
    const val NOTIF_ALERT_TEMP = 2005
    const val NOTIF_SMS = 2100
    const val NOTIF_MISSED = 2200

    fun smsTag(slot: Int, address: String): String = "sms:$slot:${ClientLogic.notificationKey(address)}"
    fun missedTag(slot: Int, number: String): String = "missed:$slot:${ClientLogic.notificationKey(number)}"

    fun createChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL_SERVICE, context.getString(R.string.ch_service), NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CHANNEL_CALL, context.getString(R.string.ch_calls), NotificationManager.IMPORTANCE_HIGH))
        nm.createNotificationChannel(NotificationChannel(CHANNEL_SMS, context.getString(R.string.ch_sms), NotificationManager.IMPORTANCE_HIGH))
        nm.createNotificationChannel(NotificationChannel(CHANNEL_ALERTS, context.getString(R.string.ch_alerts), NotificationManager.IMPORTANCE_HIGH))
    }

    fun buildServiceNotification(
        context: Context,
        prefs: ClientPrefs,
        snap: CallSnapshot,
        fallbackText: String
    ): Notification {
        if (snap.state != "idle") {
            val pi = PendingIntent.getActivity(
                context,
                11,
                ClientService.openCallIntent(context),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            // Keep NOTIF_CALL as the sole caller card while ringing; still route taps on NOTIF_SVC to IncomingCallActivity.
            if (snap.state == "ringing") {
                return NotificationCompat.Builder(context, CHANNEL_SERVICE)
                    .setSmallIcon(R.drawable.ic_notif_client)
                    .setContentTitle(fallbackText)
                    .setContentIntent(pi)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .build()
            }
            val effectiveState = snap.effectiveState()
            val baseMs = snap.effectiveConnectedBaseMs()
            val showChrono = effectiveState == "active" && baseMs > 0L
            val stateText = ClientService.formatCallState(context, effectiveState)
            val sim = prefs.formatSimEndpoint(snap.simSlot)
            return NotificationCompat.Builder(context, CHANNEL_SERVICE)
                .setSmallIcon(R.drawable.ic_call)
                .setContentTitle(snap.callerName(context))
                .setContentText("$stateText · $sim")
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setContentIntent(pi)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(showChrono)
                .apply {
                    if (showChrono) {
                        setWhen(baseMs)
                        setUsesChronometer(true)
                    }
                }
                .build()
        }
        val pi = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(context, CHANNEL_SERVICE)
            .setSmallIcon(R.drawable.ic_notif_client)
            .setContentTitle(fallbackText)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    fun showIncomingCall(context: Context, prefs: ClientPrefs, snap: CallSnapshot) {
        val fullIntent = ClientService.openCallIntent(context)
        val pi = PendingIntent.getActivity(context, 10, fullIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(context, CHANNEL_CALL)
            .setSmallIcon(R.drawable.ic_call_in)
            .setContentTitle(context.getString(R.string.notif_incoming_fmt, prefs.formatSimEndpoint(snap.simSlot)))
            .setContentText(snap.callerName(context))
            .setContentIntent(pi)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setFullScreenIntent(pi, true)
            .setOngoing(true)
            .build()
        context.getSystemService(NotificationManager::class.java).notify(NOTIF_CALL, n)
    }

    fun cancelCall(context: Context) {
        context.getSystemService(NotificationManager::class.java).cancel(NOTIF_CALL)
    }

    fun showSms(context: Context, prefs: ClientPrefs, db: ClientDb, slot: Int, address: String, body: String) {
        val tag = smsTag(slot, address)
        val open = Intent(context, SmsThreadActivity::class.java).apply {
            putExtra("sim_slot", slot)
            putExtra("address", address)
        }
        val reqCode = tag.hashCode()
        val pi = PendingIntent.getActivity(context, reqCode, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val builder = NotificationCompat.Builder(context, CHANNEL_SMS)
            .setSmallIcon(R.drawable.ic_sms)
            .setContentTitle("SMS ${prefs.formatSimShort(slot)} · ${db.lookupContactName(address) ?: address}")
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(pi)
            .setAutoCancel(true)
        ClientLogic.extractOtpCode(body)?.let { code ->
            val copyIntent = Intent(context, CopyOtpReceiver::class.java).apply {
                putExtra("otp_code", code)
                putExtra("notif_id", NOTIF_SMS)
                putExtra("notif_tag", tag)
            }
            val copyPi = PendingIntent.getBroadcast(context, reqCode, copyIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            builder.addAction(0, context.getString(R.string.notif_copy_code_fmt, code), copyPi)
        }
        context.getSystemService(NotificationManager::class.java).notify(tag, NOTIF_SMS, builder.build())
    }

    fun cancelSms(context: Context, slot: Int, address: String) {
        if (address.isBlank()) return
        context.getSystemService(NotificationManager::class.java).cancel(smsTag(slot, address), NOTIF_SMS)
    }

    fun showMissedCall(context: Context, prefs: ClientPrefs, slot: Int, number: String, contact: String) {
        val tag = missedTag(slot, number)
        val open = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("open_tab", "history")
        }
        val pi = PendingIntent.getActivity(context, tag.hashCode(), open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val who = contact.ifBlank { number.ifBlank { context.getString(R.string.call_unknown) } }
        val n = NotificationCompat.Builder(context, CHANNEL_CALL)
            .setSmallIcon(R.drawable.ic_call_missed)
            .setContentTitle(context.getString(R.string.notif_missed_fmt, prefs.formatSimShort(slot)))
            .setContentText(who)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        context.getSystemService(NotificationManager::class.java).notify(tag, NOTIF_MISSED, n)
    }

    fun cancelMissedCall(context: Context, number: String) {
        if (number.isBlank()) return
        val nm = context.getSystemService(NotificationManager::class.java)
        for (slot in 0 until ClientLogic.MAX_SIM_SLOTS) {
            nm.cancel(missedTag(slot, number), NOTIF_MISSED)
        }
    }

    fun showHealthAlert(context: Context, id: Int, title: String, text: String) {
        val pi = PendingIntent.getActivity(context, id, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(context, CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_notif_client)
            .setContentTitle(title)
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        context.getSystemService(NotificationManager::class.java).notify(id, n)
    }
}
