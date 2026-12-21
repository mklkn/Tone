package ru.gsmbridge.client

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast

class CopyOtpReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val code = intent.getStringExtra("otp_code") ?: return
        val notifId = intent.getIntExtra("notif_id", -1)
        val notifTag = intent.getStringExtra("notif_tag")
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("OTP Code", code))
        if (notifId >= 0) {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (!notifTag.isNullOrEmpty()) nm.cancel(notifTag, notifId) else nm.cancel(notifId)
        }
        Toast.makeText(context, context.getString(R.string.toast_otp_copied, code), Toast.LENGTH_SHORT).show()
    }
}
