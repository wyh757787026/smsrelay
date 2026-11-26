package com.handleapp.smsrelay

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log

class SmsNotifyListener : NotificationListenerService() {
    override fun onListenerConnected() {
        super.onListenerConnected()
        connected = true
        Log.i(TAG, "listener connected")
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        connected = false
        Log.w(TAG, "listener disconnected, requesting rebind")
        requestRebindSafe(this)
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
            dispatch(pkg, matchText, remarkText)
            return
        }

        Log.i(TAG, "sms-like notify pkg=$pkg text=${matchText.take(80)}")
        val match = SmsMatcher.match(matchText, prefs)
        if (!match.matched) {
            Log.d(TAG, "skip sms-like pkg=$pkg reason=${match.reason}")
            return
        }
        dispatch(pkg, matchText, remarkText)
    }

    private fun dispatch(pkg: String, matchText: String, remarkText: String) {
        // matchText 可含通知标题便于关键词命中；remarkText 不含裸标题，避免上报多出「抖音」
        SmsProcessor.handle(
            context = this,
            from = "通知:$pkg",
            body = matchText,
            remarkBody = remarkText,
            simSummary = "通知监听",
            slotLabel = "通知"
        )
        Log.i(TAG, "dispatched pkg=$pkg")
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

        // 在多条候选里选「最不像汇总截断」且最长的正文
        val messagingLast = extractLastMessagingText(extras)
        val ticker = n.tickerText?.toString()?.trim().orEmpty()
        val candidates = listOf(messagingLast, lines.lastOrNull().orEmpty(), big, text, ticker)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val content = candidates
            .sortedWith(
                compareBy<String> { SmsMatcher.looksTruncatedNotifyText(it) }
                    .thenByDescending { it.length }
            )
            .firstOrNull()
            .orEmpty()
        if (content.isBlank()) {
            val only = title.ifBlank { return null }
            return ExtractedNotify(matchText = only, remarkText = only)
        }
        // 标题仅用于匹配，不写入 remark，避免正文前多出「抖音」
        val matchText = if (title.isNotBlank() && !content.contains(title)) {
            "$title\n$content"
        } else {
            content
        }
        return ExtractedNotify(matchText = matchText, remarkText = content)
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

        /** 安装/更新后系统常停绑，主动请求重连（小米尤甚） */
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
                // 先拨一下组件开关，促使系统重新绑定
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
