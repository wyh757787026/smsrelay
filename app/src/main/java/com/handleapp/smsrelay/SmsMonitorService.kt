package com.handleapp.smsrelay

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.provider.Telephony
import android.util.Log
import androidx.core.app.NotificationCompat

class SmsMonitorService : Service() {
    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null
    private var observer: ContentObserver? = null

    private val pollRunnable = object : Runnable {
        override fun run() {
            scanInbox("poll")
            workerHandler?.postDelayed(this, POLL_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        NotifyHelper.ensureChannel(this)
        startForeground(NOTIF_ID, buildNotification())

        val thread = HandlerThread("sms-inbox-monitor").also { it.start() }
        workerThread = thread
        workerHandler = Handler(thread.looper)

        val obs = object : ContentObserver(workerHandler) {
            override fun onChange(selfChange: Boolean) {
                onChange(selfChange, null)
            }

            override fun onChange(selfChange: Boolean, uri: Uri?) {
                Log.d(TAG, "inbox changed: $uri")
                scanInbox("observer")
            }
        }
        observer = obs
        try {
            contentResolver.registerContentObserver(
                Telephony.Sms.Inbox.CONTENT_URI,
                true,
                obs
            )
        } catch (e: Exception) {
            Log.e(TAG, "register observer failed", e)
        }

        workerHandler?.post {
            // Seed cursor so we don't replay entire history on first boot after install
            val prefs = Prefs(this)
            if (prefs.lastSmsId <= 0L) {
                val latest = SmsInboxReader.latest(this, 1).firstOrNull()
                if (latest != null) {
                    prefs.lastSmsId = latest.id
                    Log.i(TAG, "seed lastSmsId=${latest.id}")
                }
            }
            scanInbox("startup")
            workerHandler?.postDelayed(pollRunnable, POLL_MS)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_SCAN_RECENT -> workerHandler?.post { scanRecentForTest() }
            ACTION_REFRESH -> workerHandler?.post { scanInbox("refresh") }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        workerHandler?.removeCallbacks(pollRunnable)
        observer?.let {
            try {
                contentResolver.unregisterContentObserver(it)
            } catch (_: Exception) {
            }
        }
        workerThread?.quitSafely()
        super.onDestroy()
    }

    private fun scanInbox(reason: String) {
        val prefs = Prefs(this)
        if (!prefs.listeningEnabled) return

        val afterId = prefs.lastSmsId
        val rows = SmsInboxReader.newerThan(this, afterId, 30)
        if (rows.isEmpty()) {
            Log.d(TAG, "scan($reason) no new sms afterId=$afterId")
            return
        }
        Log.i(TAG, "scan($reason) new=${rows.size} afterId=$afterId")
        for (sms in rows) {
            processOne(sms)
            if (sms.id > prefs.lastSmsId) {
                prefs.lastSmsId = sms.id
            }
        }
    }

    /** Manually scan last N messages even if already seen — for debugging HyperOS. */
    private fun scanRecentForTest() {
        val prefs = Prefs(this)
        if (!prefs.listeningEnabled) return
        EventStore.clearDedupe()
        val rows = SmsInboxReader.latest(this, 10)
        Log.i(TAG, "manual scan recent=${rows.size}")
        for (sms in rows.reversed()) {
            processOne(sms)
            if (sms.id > prefs.lastSmsId) prefs.lastSmsId = sms.id
        }
    }

    private fun processOne(sms: InboxSms) {
        val sim = if (sms.subId != null && sms.subId >= 0) {
            SimInfoHelper.fromSubscriptionId(this, sms.subId)
        } else {
            SimInfo(null, "收件箱", "未知")
        }
        SmsProcessor.handle(
            context = this,
            from = sms.from,
            body = sms.body,
            simSummary = sim.summary(),
            slotLabel = sim.slotLabel,
            simPhone = sim.phoneNumber
        )
    }

    private fun buildNotification(): Notification {
        val open = Intent(this, MainActivity::class.java)
        val pi = PendingIntent.getActivity(
            this,
            0,
            open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, NotifyHelper.CHANNEL_MONITOR)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("短信监听运行中")
            .setOngoing(true)
            .setContentIntent(pi)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    companion object {
        private const val TAG = "SmsMonitorService"
        private const val NOTIF_ID = 42
        private const val POLL_MS = 3000L
        const val ACTION_SCAN_RECENT = "com.handleapp.smsrelay.SCAN_RECENT"
        const val ACTION_REFRESH = "com.handleapp.smsrelay.REFRESH"

        fun start(context: Context) {
            val i = Intent(context, SmsMonitorService::class.java)
            context.startForegroundService(i)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, SmsMonitorService::class.java))
        }

        fun scanRecent(context: Context) {
            val i = Intent(context, SmsMonitorService::class.java).setAction(ACTION_SCAN_RECENT)
            context.startForegroundService(i)
        }
    }
}
