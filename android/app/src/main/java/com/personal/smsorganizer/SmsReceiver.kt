package com.personal.smsorganizer

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.*
import android.os.Build
import android.os.IBinder
import android.provider.Telephony
import android.widget.Toast
import androidx.core.app.NotificationCompat

class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Telephony.Sms.Intents.SMS_DELIVER_ACTION &&
            action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return

        val parts = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        val sender = parts.firstOrNull()?.displayOriginatingAddress ?: "Unknown"
        val body = parts.joinToString(separator = "") { it.displayMessageBody }
        val now = System.currentTimeMillis()

        if (action == Telephony.Sms.Intents.SMS_DELIVER_ACTION) {
            try {
                context.contentResolver.insert(Telephony.Sms.Inbox.CONTENT_URI, ContentValues().apply {
                    put(Telephony.Sms.ADDRESS, sender)
                    put(Telephony.Sms.BODY, body)
                    put(Telephony.Sms.DATE, now)
                    put(Telephony.Sms.READ, 0)
                })
            } catch (_: Exception) {}
        }

        val db = LocalSmsDb(context)
        val result = db.ingestSms(sender, body, now, isRead = false, isOutgoing = false)
        CloudBackupManager.syncToSavedCloudUri(context, db)

        if (result.otp != null) {
            showOtpNotification(context, db.resolveContactName(sender), result.otp)
        } else if (action == Telephony.Sms.Intents.SMS_DELIVER_ACTION &&
            (result.category == SmsCategory.PERSONAL || result.category == SmsCategory.TRANSACTIONS)) {
            showMessageNotification(context, db.resolveContactName(sender), body)
        }
    }

    private fun showOtpNotification(context: Context, senderName: String, otp: String) {
        val channelId = "smart_otp_channel"
        val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            mgr.createNotificationChannel(NotificationChannel(channelId, "OTP Alerts", NotificationManager.IMPORTANCE_HIGH))
        }

        val copyIntent = Intent(context, CopyOtpReceiver::class.java).apply {
            putExtra("otp", otp)
            putExtra("notif_id", otp.hashCode())
        }
        val pendingCopy = PendingIntent.getBroadcast(
            context, otp.hashCode(), copyIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notif = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("OTP: $otp • $senderName")
            .setContentText("Tap Copy to copy verification code")
            .addAction(android.R.drawable.ic_menu_edit, "Copy $otp", pendingCopy)
            .setAutoCancel(true)
            .build()

        mgr.notify(otp.hashCode(), notif)
    }

    private fun showMessageNotification(context: Context, senderName: String, body: String) {
        val channelId = "smart_msg_channel"
        val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            mgr.createNotificationChannel(NotificationChannel(channelId, "Important Messages", NotificationManager.IMPORTANCE_DEFAULT))
        }

        val openIntent = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(android.R.drawable.ic_dialog_email)
            .setContentTitle(senderName)
            .setContentText(body)
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .build()

        mgr.notify(senderName.hashCode(), notif)
    }
}

class CopyOtpReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val otp = intent.getStringExtra("otp") ?: return
        val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cb.setPrimaryClip(ClipData.newPlainText("OTP", otp))

        val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        mgr.cancel(intent.getIntExtra("notif_id", 0))
        Toast.makeText(context, "Copied $otp", Toast.LENGTH_SHORT).show()
    }
}

class MmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {}
}

class HeadlessSmsSendService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null
}
