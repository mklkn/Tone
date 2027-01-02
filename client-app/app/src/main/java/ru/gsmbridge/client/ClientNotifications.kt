package ru.gsmbridge.client

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.Person

/** Owns all Tone Client notification channels, builders, and cancellation helpers. */
internal object ClientNotifications {
    const val CHANNEL_SERVICE = "gsm_client_svc"
    const val CHANNEL_CALL = "gsm_client_call"
    const val CHANNEL_INCOMING_CALL = "gsm_client_incoming_call"
    const val CHANNEL_ONGOING_CALL = "gsm_client_ongoing_call"
    const val CHANNEL_SMS = "gsm_client_sms"
    const val CHANNEL_ALERTS = "gsm_client_alerts"
    const val CHANNEL_UPDATES = "gsm_client_updates"

    const val GROUP_SERVICE = "tone_service"
    const val GROUP_UPDATES = "tone_updates"
    const val GROUP_FAILOVER = "tone_failover"

    const val NOTIF_SVC = 2001
    const val NOTIF_CALL = 2002
    const val NOTIF_ALERT_OFFLINE = 2003
    const val NOTIF_ALERT_BATTERY = 2004
    const val NOTIF_ALERT_TEMP = 2005
    const val NOTIF_ALERT_FAILOVER = 2008
    const val NOTIF_SMS = 2100
    const val NOTIF_MISSED = 2200

    private const val REQ_CALL_ANSWER = 2011
    private const val REQ_CALL_DECLINE = 2012
    private const val REQ_CALL_HANGUP = 2013
    private const val REQ_CALL_MUTE = 2014
    private const val REQ_CALL_ROUTE = 2015

    private const val MAX_UNREAD_LINES_PER_THREAD = 8
    private const val MAX_TRACKED_SMS_THREADS = 32
    @Volatile private var activeSmsThreadKey: String? = null
    private val smsUnreadLock = Any()
    private val smsUnreadLines = LinkedHashMap<String, ArrayDeque<String>>()

    fun smsTag(slot: Int, address: String): String = "sms:$slot:${ClientLogic.notificationKey(address)}"
    fun missedTag(slot: Int, number: String): String = "missed:$slot:${ClientLogic.notificationKey(number)}"

    private fun callActionPendingIntent(context: Context, reqCode: Int, action: String): PendingIntent {
        val intent = Intent(context, ClientService::class.java).setAction(action)
        return PendingIntent.getService(
            context,
            reqCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun setActiveSmsThread(slot: Int?, address: String?) {
        activeSmsThreadKey = if (slot != null && !address.isNullOrBlank()) smsTag(slot, address) else null
    }

    fun isActiveSmsThread(slot: Int, address: String): Boolean {
        val active = activeSmsThreadKey ?: return false
        return address.isNotBlank() && active == smsTag(slot, address)
    }

    fun createChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL_SERVICE, context.getString(R.string.ch_service), NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CHANNEL_CALL, context.getString(R.string.ch_calls), NotificationManager.IMPORTANCE_HIGH))
        val incomingCh = NotificationChannel(
            CHANNEL_INCOMING_CALL,
            context.getString(R.string.ch_incoming_calls),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            setSound(null, null)
            enableVibration(false)
        }
        nm.createNotificationChannel(incomingCh)
        // Silent IMPORTANCE_DEFAULT channel lets Android 12+ show the live CallStyle status-bar timer chip
        // without audible chimes when mute/speaker actions refresh the notification.
        val ongoingCh = NotificationChannel(
            CHANNEL_ONGOING_CALL,
            context.getString(R.string.ch_ongoing_calls),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            setSound(null, null)
            enableVibration(false)
        }
        nm.createNotificationChannel(ongoingCh)
        nm.createNotificationChannel(NotificationChannel(CHANNEL_SMS, context.getString(R.string.ch_sms), NotificationManager.IMPORTANCE_HIGH))
        nm.createNotificationChannel(NotificationChannel(CHANNEL_ALERTS, context.getString(R.string.ch_alerts), NotificationManager.IMPORTANCE_HIGH))
        nm.createNotificationChannel(NotificationChannel(CHANNEL_UPDATES, context.getString(R.string.ch_updates), NotificationManager.IMPORTANCE_DEFAULT))
    }

    fun buildServiceNotification(
        context: Context,
        prefs: ClientPrefs,
        snap: CallSnapshot,
        fallbackText: String,
        audioRoute: AudioRoute = AudioRoute.EARPIECE,
        isBluetoothAudio: Boolean = false,
        hasLocalAudio: Boolean = true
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
                    .setGroup(GROUP_SERVICE)
                    .build()
            }
            val effectiveState = snap.effectiveState()
            val baseMs = snap.effectiveConnectedBaseMs()
            val showChrono = effectiveState == "active" && baseMs > 0L
            val stateText = ClientService.formatCallState(context, effectiveState)
            val sim = prefs.formatSimEndpoint(snap.simSlot)
            val callerName = snap.callerName(context)
            val hangupPi = callActionPendingIntent(context, REQ_CALL_HANGUP, ClientService.ACTION_CALL_HANGUP)
            val muteIcon = if (snap.muted) R.drawable.ic_mic_off else R.drawable.ic_mic
            val muteLabel = context.getString(
                if (snap.muted) R.string.notif_action_unmute else R.string.notif_action_mute
            )
            val mutePi = callActionPendingIntent(context, REQ_CALL_MUTE, ClientService.ACTION_CALL_TOGGLE_MUTE)
            val (routeIcon, routeLabel) = when {
                audioRoute == AudioRoute.HEADSET && isBluetoothAudio -> R.drawable.ic_bluetooth to "Bluetooth"
                audioRoute == AudioRoute.HEADSET -> R.drawable.ic_headset to context.getString(R.string.notif_action_headset)
                audioRoute == AudioRoute.SPEAKER -> R.drawable.ic_speaker to context.getString(R.string.notif_action_speaker_on)
                else -> R.drawable.ic_speaker to context.getString(R.string.notif_action_speaker)
            }
            val routePi = callActionPendingIntent(context, REQ_CALL_ROUTE, ClientService.ACTION_CALL_CYCLE_ROUTE)

            // Use platform Notification.CallStyle on API 31+: AndroidX NotificationCompat.CallStyle
            // drops the 2nd custom action (Speaker) even when Answer is absent in forOngoingCall().
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val nativeCaller = android.app.Person.Builder()
                    .setName(callerName)
                    .setImportant(true)
                    .build()
                val nb = Notification.Builder(context, CHANNEL_ONGOING_CALL)
                    .setSmallIcon(R.drawable.ic_call)
                    .setContentTitle(callerName)
                    .setContentText("$stateText · $sim")
                    .setCategory(Notification.CATEGORY_CALL)
                    .setContentIntent(pi)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setStyle(Notification.CallStyle.forOngoingCall(nativeCaller, hangupPi))
                    .setShowWhen(showChrono)
                    .apply {
                        if (showChrono) {
                            setWhen(baseMs)
                            setUsesChronometer(true)
                        }
                    }
                if (hasLocalAudio) {
                    nb.addAction(Notification.Action.Builder(Icon.createWithResource(context, muteIcon), muteLabel, mutePi).build())
                    nb.addAction(Notification.Action.Builder(Icon.createWithResource(context, routeIcon), routeLabel, routePi).build())
                }
                return nb.build()
            }

            // API 29-30: AndroidX NotificationCompat.CallStyle silently drops the 2nd custom action (Speaker),
            // so build a standard call notification with explicit Hang Up + Mute + Audio Route actions.
            val builder = NotificationCompat.Builder(context, CHANNEL_ONGOING_CALL)
                .setSmallIcon(R.drawable.ic_call)
                .setContentTitle(callerName)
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
                .addAction(R.drawable.ic_call_end, context.getString(R.string.call_btn_hangup), hangupPi)
            if (hasLocalAudio) {
                builder.addAction(muteIcon, muteLabel, mutePi)
                builder.addAction(routeIcon, routeLabel, routePi)
            }
            return builder.build()
        }
        val openMain = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pi = PendingIntent.getActivity(
            context,
            0,
            openMain,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(context, CHANNEL_SERVICE)
            .setSmallIcon(R.drawable.ic_notif_client)
            .setContentTitle(fallbackText)
            .setContentIntent(pi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setGroup(GROUP_SERVICE)
            .build()
    }

    internal fun buildIncomingCallNotification(
        context: Context,
        prefs: ClientPrefs,
        snap: CallSnapshot
    ): Notification {
        val fullIntent = ClientService.openCallIntent(context)
        val pi = PendingIntent.getActivity(context, 10, fullIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val callerName = snap.callerName(context)
        val caller = Person.Builder()
            .setName(callerName)
            .setImportant(true)
            .build()
        val declinePi = callActionPendingIntent(context, REQ_CALL_DECLINE, ClientService.ACTION_CALL_HANGUP)
        val answerPi = callActionPendingIntent(context, REQ_CALL_ANSWER, ClientService.ACTION_CALL_ANSWER)
        return NotificationCompat.Builder(context, CHANNEL_INCOMING_CALL)
            .setSmallIcon(R.drawable.ic_call_in)
            .setContentTitle(callerName)
            .setContentText(context.getString(R.string.notif_incoming_fmt, prefs.formatSimEndpoint(snap.simSlot)))
            .setContentIntent(pi)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setStyle(NotificationCompat.CallStyle.forIncomingCall(caller, declinePi, answerPi))
            .setFullScreenIntent(pi, true)
            .setOngoing(true)
            .build()
    }

    fun showIncomingCall(context: Context, prefs: ClientPrefs, snap: CallSnapshot) {
        val n = buildIncomingCallNotification(context, prefs, snap)
        context.getSystemService(NotificationManager::class.java).notify(NOTIF_CALL, n)
    }

    fun cancelCall(context: Context) {
        context.getSystemService(NotificationManager::class.java).cancel(NOTIF_CALL)
    }

    fun showSms(context: Context, prefs: ClientPrefs, db: ClientDb, slot: Int, address: String, body: String) {
        if (isActiveSmsThread(slot, address)) return
        val tag = smsTag(slot, address)
        val lines = synchronized(smsUnreadLock) {
            val deque = smsUnreadLines.remove(tag) ?: ArrayDeque()
            deque.addLast(body)
            while (deque.size > MAX_UNREAD_LINES_PER_THREAD) deque.removeFirst()
            smsUnreadLines[tag] = deque
            while (smsUnreadLines.size > MAX_TRACKED_SMS_THREADS) {
                val iter = smsUnreadLines.entries.iterator()
                if (iter.hasNext()) { iter.next(); iter.remove() } else break
            }
            deque.toList()
        }
        val open = Intent(context, SmsThreadActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("sim_slot", slot)
            putExtra("address", address)
        }
        val reqCode = tag.hashCode()
        val pi = PendingIntent.getActivity(context, reqCode, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val dismissIntent = Intent(context, CopyOtpReceiver::class.java).apply {
            action = CopyOtpReceiver.ACTION_SMS_DISMISSED
            putExtra("sim_slot", slot)
            putExtra("address", address)
        }
        val dismissPi = PendingIntent.getBroadcast(context, reqCode xor 0x5A5A, dismissIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val title = "SMS ${prefs.formatSimShort(slot)} · ${db.lookupContactName(address) ?: address}"
        val builder = NotificationCompat.Builder(context, CHANNEL_SMS)
            .setSmallIcon(R.drawable.ic_sms)
            .setContentTitle(title)
            .setContentText(body)
            .setContentIntent(pi)
            .setDeleteIntent(dismissPi)
            .setAutoCancel(true)
        if (lines.size > 1) {
            val inbox = NotificationCompat.InboxStyle().setBigContentTitle(title)
            for (line in lines) inbox.addLine(line)
            builder.setNumber(lines.size).setStyle(inbox)
        } else {
            builder.setStyle(NotificationCompat.BigTextStyle().bigText(body))
        }
        ClientLogic.extractOtpCode(body)?.let { code ->
            val copyIntent = Intent(context, CopyOtpReceiver::class.java).apply {
                putExtra("otp_code", code)
                putExtra("notif_id", NOTIF_SMS)
                putExtra("notif_tag", tag)
                putExtra("sim_slot", slot)
                putExtra("address", address)
            }
            val copyPi = PendingIntent.getBroadcast(context, reqCode, copyIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            builder.addAction(0, context.getString(R.string.notif_copy_code_fmt, code), copyPi)
        }
        context.getSystemService(NotificationManager::class.java).notify(tag, NOTIF_SMS, builder.build())
    }

    fun clearUnreadLines(slot: Int, address: String) {
        if (address.isBlank()) return
        val tag = smsTag(slot, address)
        synchronized(smsUnreadLock) { smsUnreadLines.remove(tag) }
    }

    fun cancelSms(context: Context, slot: Int, address: String) {
        if (address.isBlank()) return
        val tag = smsTag(slot, address)
        synchronized(smsUnreadLock) { smsUnreadLines.remove(tag) }
        context.getSystemService(NotificationManager::class.java).cancel(tag, NOTIF_SMS)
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
        val open = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pi = PendingIntent.getActivity(context, id, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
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

    fun showFailoverNotice(context: Context, title: String, text: String) {
        val open = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pi = PendingIntent.getActivity(
            context,
            NOTIF_ALERT_FAILOVER,
            open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val n = NotificationCompat.Builder(context, CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_notif_client)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(pi)
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .setGroup(GROUP_FAILOVER)
            .build()
        context.getSystemService(NotificationManager::class.java).notify(NOTIF_ALERT_FAILOVER, n)
    }

    fun cancelFailoverNotice(context: Context) {
        context.getSystemService(NotificationManager::class.java).cancel(NOTIF_ALERT_FAILOVER)
    }
}
