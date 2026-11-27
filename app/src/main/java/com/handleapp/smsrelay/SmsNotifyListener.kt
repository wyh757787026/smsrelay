package com.handleapp.smsrelay

import android.app.Notification
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.provider.Telephony
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log

class SmsNotifyListener : NotificationListenerService() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var smsReceiver: BroadcastReceiver? = null

    override fun onListenerConnected() {
        super.onListenerConnected()
        connected = true
        Log.i(TAG, "listener connected")
        val prefs = Prefs(this)
        prefs.syncSubIdsFromSystem(SimInfoHelper.listActiveSims(this))
        prefs.clearSourceSubMap()
        SmsInboxReader.dumpVisible(this)
        registerSmsReceiver()
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        connected = false
        unregisterSmsReceiver()
        Log.w(TAG, "listener disconnected, requesting rebind")
        requestRebindSafe(this)
    }

    override fun onDestroy() {
        unregisterSmsReceiver()
        super.onDestroy()
    }

    private fun registerSmsReceiver() {
        if (smsReceiver != null) return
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
                    "NLS SMS_RECEIVED from=$from slot=${sim.slotIndex} subId=${sim.subscriptionId} " +
                        "rawSub=${SimInfoHelper.readSubscriptionIdRaw(intent)} " +
                        "slotExtra=${SimInfoHelper.slotOrPhoneIdFromIntent(intent)}"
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
                ) { pending.finish() }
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
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(receiver, filter)
            }
            Log.i(TAG, "NLS SMS_RECEIVED registered")
        } catch (e: Exception) {
            Log.e(TAG, "NLS register SMS failed", e)
            smsReceiver = null
        }
    }

    private fun unregisterSmsReceiver() {
        val r = smsReceiver ?: return
        try {
            unregisterReceiver(r)
        } catch (_: Exception) {
        }
        smsReceiver = null
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val prefs = Prefs(this)
        if (!prefs.listeningEnabled) return

        val pkg = sbn.packageName ?: return
        if (pkg == packageName || pkg == "com.handleapp.smsrelay") {
            return
        }

        val extracted = extractNotify(sbn) ?: run {
            Log.d(TAG, "empty text pkg=$pkg")
            return
        }
        val matchText = extracted.matchText
        val remarkText = extracted.remarkText
        if (matchText.contains("短信命中") || matchText.contains("← 通知:")) {
            return
        }

        if (!isSmsLikePackage(pkg)) {
            val match = SmsMatcher.match(matchText, prefs)
            if (!match.matched || match.code.isNullOrBlank()) {
                Log.d(TAG, "skip non-sms pkg=$pkg reason=${match.reason} text=${matchText.take(80)}")
                return
            }
            Log.i(TAG, "hit from non-sms pkg=$pkg")
            dispatch(pkg, matchText, remarkText, sbn)
            return
        }

        Log.i(TAG, "sms-like notify pkg=$pkg channel=${sbn.notification?.channelId} text=${matchText.take(80)}")
        val match = SmsMatcher.match(matchText, prefs)
        if (!match.matched) {
            Log.d(TAG, "skip sms-like pkg=$pkg reason=${match.reason}")
            return
        }
        dispatch(pkg, matchText, remarkText, sbn)
    }

    private fun dispatch(
        pkg: String,
        matchText: String,
        remarkText: String,
        sbn: StatusBarNotification
    ) {
        val sim = SimInfoHelper.fromNotifyExtras(this, sbn.notification?.extras)
        logExtras(sbn)
        // 稍等广播/收件箱；验证码短号在小米上常读不到卡槽，届时会弹卡1/卡2 选择
        mainHandler.postDelayed({
            SmsProcessor.handle(
                context = this,
                from = "通知:$pkg",
                body = matchText,
                remarkBody = remarkText,
                simSummary = sim?.summary() ?: "通知监听",
                slotLabel = sim?.slotLabel ?: "通知",
                simPhone = sim?.phoneNumber,
                simSlotIndex = sim?.slotIndex,
                subscriptionId = sim?.subscriptionId
            )
            Log.i(
                TAG,
                "dispatched pkg=$pkg slot=${sim?.slotIndex} subId=${sim?.subscriptionId}"
            )
        }, 1500L)
    }

    private fun logExtras(sbn: StatusBarNotification) {
        val extras = sbn.notification?.extras ?: return
        val keys = extras.keySet().orEmpty().sorted()
        Log.i(TAG, "notify ALL keys=${keys.joinToString()}")
        for (k in keys) {
            val v = extras.get(k)
            val s = v?.toString().orEmpty()
            if (s.length > 200) {
                Log.i(TAG, "extra[$k]=${s.take(200)}…")
            } else {
                Log.i(TAG, "extra[$k]=$v")
            }
        }
    }

    private data class ExtractedNotify(
        val matchText: String,
        val remarkText: String
    )

    private fun extractNotify(sbn: StatusBarNotification): ExtractedNotify? {
        val n = sbn.notification ?: return null
        val extras = n.extras ?: return null
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        val big = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim().orEmpty()
        val lines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            ?.mapNotNull { it?.toString()?.trim()?.takeIf { s -> s.isNotEmpty() } }
            .orEmpty()

        // 小米折叠验证码：verify_code / miui.focus.param，勿与 ticker/正文重复拼接
        val focus = parseMiuiFocus(extras)
        val verifyCode = extras.getString("verify_code")?.trim().orEmpty()
            .ifBlank { focus?.code.orEmpty() }

        val messagingLast = extractLastMessagingText(extras)
        val ticker = n.tickerText?.toString()?.trim().orEmpty()
        val candidates = listOf(messagingLast, lines.lastOrNull().orEmpty(), big, text, ticker)
            .map { stripNotifyTickerPrefix(it.trim(), title) }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        var content = candidates
            .sortedWith(
                compareBy<String> { SmsMatcher.looksTruncatedNotifyText(it) }
                    .thenByDescending { scoreNotifyBody(it, verifyCode) }
            )
            .firstOrNull()
            .orEmpty()

        // 仅当正文缺失/截断/不含验证码时，才用 focus 拼一条短匹配文，绝不把完整正文再粘一遍
        val contentOk = content.isNotBlank() &&
            !SmsMatcher.looksTruncatedNotifyText(content) &&
            (verifyCode.isBlank() || content.contains(verifyCode))
        if (!contentOk) {
            val src = focus?.source?.ifBlank { null } ?: title.ifBlank { null }
            val code = verifyCode.ifBlank { focus?.code.orEmpty() }
            if (code.isNotBlank()) {
                content = buildString {
                    if (!src.isNullOrBlank()) append("【").append(src).append("】")
                    append("验证码：").append(code)
                }
            } else if (content.isBlank()) {
                content = title
            }
        }

        if (content.isBlank()) return null

        // 标题已在【信源】里时不要再前置裸标题，避免「猪八戒网：【猪八戒网】…」
        val matchText = content
        val remark = content
        return ExtractedNotify(matchText = matchText, remarkText = remark)
    }

    /** ticker 常见「猪八戒网: 【猪八戒网】正文」→ 去掉前缀 */
    private fun stripNotifyTickerPrefix(raw: String, title: String): String {
        var s = raw.trim()
        if (s.isEmpty()) return s
        val titles = listOf(title.trim(), title.trim().removeSurrounding("【", "】")).filter { it.isNotEmpty() }
        for (t in titles) {
            for (sep in listOf("：", ":", " ")) {
                val p = t + sep
                if (s.startsWith(p)) {
                    s = s.removePrefix(p).trim()
                }
            }
        }
        return s
    }

    private fun scoreNotifyBody(body: String, code: String): Int {
        var score = body.length
        if (code.isNotBlank() && body.contains(code)) score += 1000
        if (body.contains('【')) score += 50
        if (body.contains("验证码")) score += 30
        return score
    }

    private data class MiuiFocus(val code: String, val source: String)

    private fun parseMiuiFocus(extras: android.os.Bundle): MiuiFocus? {
        val raw = extras.getString("miui.focus.param") ?: return null
        return try {
            val obj = org.json.JSONObject(raw)
            val code = obj.optString("title").trim()
            val source = obj.optString("desc1").trim()
            if (code.isBlank() && source.isBlank()) null
            else MiuiFocus(code = code, source = source)
        } catch (_: Exception) {
            null
        }
    }

    private fun extractLastMessagingText(extras: android.os.Bundle): String {
        return try {
            @Suppress("DEPRECATION")
            val arr = extras.getParcelableArray(Notification.EXTRA_MESSAGES) ?: return ""
            val messages = Notification.MessagingStyle.Message.getMessagesFromBundleArray(arr)
            messages.lastOrNull()?.text?.toString()?.trim().orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    private fun isSmsLikePackage(pkg: String): Boolean {
        val p = pkg.lowercase()
        return p.contains("mms") ||
            p.contains("sms") ||
            p.contains("messaging") ||
            p == "com.android.mms" ||
            p == "com.miui.smsextra" ||
            p.startsWith("com.google.android.apps.messaging")
    }

    companion object {
        private const val TAG = "SmsNotifyListener"

        @Volatile
        var connected: Boolean = false
            private set

        fun isEnabled(context: Context): Boolean {
            val cn = ComponentName(context, SmsNotifyListener::class.java)
            val flat = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners"
            ) ?: return false
            return flat.split(':').any {
                ComponentName.unflattenFromString(it)?.flattenToString() == cn.flattenToString() ||
                    it.contains(context.packageName)
            }
        }

        fun ensureBound(context: Context) {
            if (!isEnabled(context)) {
                connected = false
                return
            }
            if (connected) return
            requestRebindSafe(context)
        }

        fun requestRebindSafe(context: Context) {
            val cn = ComponentName(context, SmsNotifyListener::class.java)
            try {
                val pm = context.packageManager
                pm.setComponentEnabledSetting(
                    cn,
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP
                )
                pm.setComponentEnabledSetting(
                    cn,
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP
                )
            } catch (e: Exception) {
                Log.w(TAG, "toggle component failed", e)
            }
            try {
                requestRebind(cn)
                Log.i(TAG, "requestRebind issued")
            } catch (e: Exception) {
                Log.w(TAG, "requestRebind failed", e)
            }
        }

        fun openSettings(context: Context) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
                    context.startActivity(
                        Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                } else {
                    context.startActivity(
                        Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }
            } catch (_: Exception) {
                context.startActivity(
                    Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }
    }
}
