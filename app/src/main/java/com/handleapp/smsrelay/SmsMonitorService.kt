package com.handleapp.smsrelay

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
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
    private var smsReceiver: BroadcastReceiver? = null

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

        Prefs(this).syncSubIdsFromSystem(SimInfoHelper.listActiveSims(this))

        val obs = object : ContentObserver(workerHandler) {
            override fun onChange(selfChange: Boolean) {
                onChange(selfChange, null)
            }

            override fun onChange(selfChange: Boolean, uri: Uri?) {
                Log.i(TAG, "inbox changed: $uri")
                if (uri != null) {
                    val byId = SmsInboxReader.findByUri(this@SmsMonitorService, uri)
                    if (byId != null) {
                        Log.i(TAG, "uri sms id=${byId.id} subId=${byId.subId}")
                        processOne(byId)
                        val prefs = Prefs(this@SmsMonitorService)
                        if (byId.id > prefs.lastSmsId) prefs.lastSmsId = byId.id
                    }
                }
                scanInbox("observer")
            }
        }
        observer = obs
        try {
            contentResolver.registerContentObserver(Telephony.Sms.Inbox.CONTENT_URI, true, obs)
            contentResolver.registerContentObserver(Telephony.Sms.CONTENT_URI, true, obs)
        } catch (e: Exception) {
            Log.e(TAG, "register observer failed", e)
        }

        registerDynamicSmsReceiver()

        workerHandler?.post {
            val prefs = Prefs(this)
            if (prefs.lastSmsId <= 0L) {
                val latest = SmsInboxReader.latest(this, 1).firstOrNull()
                if (latest != null) {
                    prefs.lastSmsId = latest.id
                    Log.i(TAG, "seed lastSmsId=${latest.id}")
                }
            }
            prefs.clearSourceSubMap()
            SmsInboxReader.dumpVisible(this)
            // 用 id 探测纠正过旧的 lastSmsId（小米 list 查询常看不到新短信）
            val probed = SmsInboxReader.probeIdsAbove(this, prefs.lastSmsId, span = 2500)
            if (probed.isNotEmpty()) {
                Log.i(TAG, "startup probe new=${probed.size} maxId=${probed.maxOf { it.id }}")
                for (sms in probed) processOne(sms)
                prefs.lastSmsId = probed.maxOf { it.id }
            }
            Log.i(
                TAG,
                "startup lastId=${prefs.lastSmsId} subMap=${prefs.sim1SubId}/${prefs.sim2SubId}"
            )
            scanInbox("startup")
            workerHandler?.postDelayed(pollRunnable, POLL_MS)
        }
    }

    private fun registerDynamicSmsReceiver() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (context == null || intent == null) return
                if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
                val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
                if (messages.isEmpty()) return
                val from = messages.firstOrNull()?.displayOriginatingAddress ?: "未知"
                val body = messages.joinToString(separator = "") { it.messageBody ?: "" }
                val sim = SimInfoHelper.fromIntent(context, intent)
                Log.i(
                    TAG,
                    "dynamic SMS_RECEIVED from=$from slot=${sim.slotIndex} " +
                        "subId=${sim.subscriptionId} extras=${intent.extras?.keySet()}"
                )
                val pending = goAsync()
                SmsProcessor.handle(
                    context = context,
                    from = from,
                    body = body,
                    simSummary = sim.summary(),
                    slotLabel = sim.slotLabel,
                    simPhone = sim.phoneNumber,
                    simSlotIndex = sim.slotIndex,
                    subscriptionId = sim.subscriptionId
                ) {
                    pending.finish()
                }
            }
        }
        smsReceiver = receiver
        val filter = IntentFilter(Telephony.Sms.Intents.SMS_RECEIVED_ACTION).apply {
            priority = IntentFilter.SYSTEM_HIGH_PRIORITY
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(receiver, filter)
            }
            Log.i(TAG, "dynamic SMS_RECEIVED registered")
        } catch (e: Exception) {
            Log.e(TAG, "register SMS receiver failed", e)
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
        smsReceiver?.let {
            try {
                unregisterReceiver(it)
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
            simPhone = sim.phoneNumber,
            simSlotIndex = sim.slotIndex
                ?: SimInfoHelper.slotIndexFromSubId(this, sms.subId),
            subscriptionId = sms.subId ?: sim.subscriptionId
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
