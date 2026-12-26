package ru.gsmbridge.client

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast
import ru.gsmbridge.shared.SharedHelpers

class CopyOtpReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val code = intent.getStringExtra("otp_code") ?: return
        val notifId = intent.getIntExtra("notif_id", -1)
        val notifTag = intent.getStringExtra("notif_tag")
        val slot = intent.getIntExtra("sim_slot", -1)
        val addr = intent.getStringExtra("address")?.trim().orEmpty()

        SharedHelpers.copySensitiveToClipboard(context, "OTP Code", code)

        if (slot >= 0 && addr.isNotEmpty()) {
            ClientNotifications.cancelSms(context, slot, addr)
        }
        if (notifId >= 0 && (slot < 0 || addr.isEmpty() || notifId != ClientNotifications.NOTIF_SMS)) {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (!notifTag.isNullOrEmpty()) nm.cancel(notifTag, notifId) else nm.cancel(notifId)
        }

        Toast.makeText(context, context.getString(R.string.toast_otp_copied_generic), Toast.LENGTH_SHORT).show()

        if (slot >= 0 && addr.isNotEmpty()) {
            val appCtx = context.applicationContext
            val pending = goAsync()
            Thread {
                try {
                    val (readIds, maxTs) = ClientDb.getInstance(appCtx).markThreadRead(slot, addr)
                    val effectiveTs = if (maxTs > 0L) maxTs else System.currentTimeMillis()
                    ClientService.instance?.markSmsRead(readIds, slot, addr, effectiveTs)
                    ClientService.notifySmsUpdated()
                } catch (_: Throwable) {
                } finally {
                    pending.finish()
                }
            }.start()
        }
    }
}
