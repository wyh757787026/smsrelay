package com.handleapp.smsrelay

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import android.widget.Toast

/**
 * 通知上点选卡1/卡2后完成上报（小米对验证码短号常隐藏收件箱卡槽）。
 */
class SimPickReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_PICK) return
        val pendingId = intent.getStringExtra(EXTRA_PENDING_ID) ?: return
        val slot = intent.getIntExtra(EXTRA_SLOT, -1)
        val notifyId = intent.getIntExtra(EXTRA_NOTIFY_ID, -1)
        val report = PendingReportStore.take(pendingId)
        if (report == null) {
            Toast.makeText(context, "该验证码已处理或已过期", Toast.LENGTH_SHORT).show()
            cancelNotify(context, notifyId)
            return
        }
        val prefs = Prefs(context)
        val phone = prefs.phoneForSlot(slot)
        if (phone.isNullOrBlank()) {
            Toast.makeText(context, "请先在设置里填写卡${slot + 1}手机号", Toast.LENGTH_LONG).show()
            PendingReportStore.put(report)
            return
        }
        Log.i(TAG, "user picked slot=$slot phone=$phone code=${report.code}")
        cancelNotify(context, notifyId)
        PendingReportStore.removeByCode(report.code)
        SmsProcessor.handle(
            context = context,
            from = report.from,
            body = report.cleanBody,
            remarkBody = report.cleanBody,
            simSummary = "手动选卡${slot + 1}",
            slotLabel = "卡${slot + 1}",
            simPhone = phone,
            simSlotIndex = slot,
            subscriptionId = when (slot) {
                0 -> prefs.sim1SubId.takeIf { it >= 0 }
                1 -> prefs.sim2SubId.takeIf { it >= 0 }
                else -> null
            }
        )
        Toast.makeText(context, "已按卡${slot + 1}（$phone）上报", Toast.LENGTH_SHORT).show()
    }

    private fun cancelNotify(context: Context, notifyId: Int) {
        if (notifyId < 0) return
        try {
            context.getSystemService(NotificationManager::class.java)?.cancel(notifyId)
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val TAG = "SimPickReceiver"
        const val ACTION_PICK = "com.handleapp.smsrelay.ACTION_PICK_SIM"
        const val EXTRA_PENDING_ID = "pending_id"
        const val EXTRA_SLOT = "slot"
        const val EXTRA_NOTIFY_ID = "notify_id"
    }
}
