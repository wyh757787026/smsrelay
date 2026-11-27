package com.handleapp.smsrelay

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.util.Log

class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return

        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        if (messages.isEmpty()) return

        val from = messages.firstOrNull()?.displayOriginatingAddress ?: "未知"
        val body = messages.joinToString(separator = "") { it.messageBody ?: "" }
        val sim = SimInfoHelper.fromIntent(context, intent)
        Log.i(
            TAG,
            "broadcast SMS from=$from slot=${sim.slotIndex} subId=${sim.subscriptionId} " +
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
        ) {
            pending.finish()
        }
    }

    companion object {
        private const val TAG = "SmsReceiver"
    }
}
