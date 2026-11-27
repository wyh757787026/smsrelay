package com.handleapp.smsrelay

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat

object NotifyHelper {
    private const val CHANNEL_ID = "sms_hit"
    const val CHANNEL_MONITOR = "sms_monitor"
    private var notifyId = 1000

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val mgr = context.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = context.getString(R.string.notification_channel_desc)
        }
        mgr.createNotificationChannel(channel)
        val monitor = NotificationChannel(
            CHANNEL_MONITOR,
            "短信监听服务",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "收件箱兜底监听运行中"
        }
        mgr.createNotificationChannel(monitor)
    }

    fun showHit(
        context: Context,
        title: String,
        content: String
    ) {
        ensureChannel(context)
        val open = Intent(context, MainActivity::class.java)
        val pi = PendingIntent.getActivity(
            context,
            0,
            open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(content)
            .setStyle(NotificationCompat.BigTextStyle().bigText(content))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()

        try {
            NotificationManagerCompat.from(context).notify(notifyId++, notification)
        } catch (_: SecurityException) {
            // Notification permission missing on API 33+
        }
    }

    /** 自动识别不到收信卡时，让用户点选卡1/卡2 */
    fun showPickSim(
        context: Context,
        pendingId: String,
        code: String,
        sourceName: String
    ): Int {
        ensureChannel(context)
        val id = notifyId++
        fun pickPi(slot: Int): PendingIntent {
            val i = Intent(context, SimPickReceiver::class.java)
                .setAction(SimPickReceiver.ACTION_PICK)
                .putExtra(SimPickReceiver.EXTRA_PENDING_ID, pendingId)
                .putExtra(SimPickReceiver.EXTRA_SLOT, slot)
                .putExtra(SimPickReceiver.EXTRA_NOTIFY_ID, id)
            return PendingIntent.getBroadcast(
                context,
                id * 10 + slot,
                i,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
        val title = "验证码 $code · 请选择收信卡"
        val text = buildString {
            if (sourceName.isNotBlank()) append(sourceName).append(" · ")
            append("系统未返回卡槽，请点选卡1或卡2完成上报")
        }
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .addAction(0, "卡1", pickPi(0))
            .addAction(0, "卡2", pickPi(1))
            .build()
        try {
            NotificationManagerCompat.from(context).notify(id, notification)
        } catch (_: SecurityException) {
        }
        return id
    }
}
