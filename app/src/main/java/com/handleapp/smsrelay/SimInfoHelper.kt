package com.handleapp.smsrelay

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat

data class SimInfo(
    val subscriptionId: Int?,
    val slotLabel: String,
    val displayName: String,
    val phoneNumber: String? = null
) {
    fun summary(): String {
        val name = displayName.ifBlank { "未知卡名" }
        val phone = phoneNumber?.takeIf { it.isNotBlank() }
        val base = if (subscriptionId == null) {
            "未知SIM · $name"
        } else {
            "$slotLabel · $name"
        }
        return if (phone != null) "$base · $phone" else base
    }
}

object SimInfoHelper {
    fun fromIntent(context: Context, intent: Intent): SimInfo {
        val subId = readSubscriptionId(intent)
        return fromSubscriptionId(context, subId)
    }

    fun fromSubscriptionId(context: Context, subId: Int?): SimInfo {
        if (subId == null || subId < 0) {
            return SimInfo(null, "未知SIM", "未知", guessAnyLineNumber(context))
        }

        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return SimInfo(subId, "sub:$subId", "需电话权限", null)
        }

        return try {
            val sm = context.getSystemService(SubscriptionManager::class.java)
            val info = sm?.activeSubscriptionInfoList?.firstOrNull { it.subscriptionId == subId }
                ?: sm?.getActiveSubscriptionInfo(subId)

            if (info == null) {
                SimInfo(subId, "sub:$subId", "未知", null)
            } else {
                val slot = info.simSlotIndex
                val slotLabel = if (slot >= 0) "SIM${slot + 1}" else "sub:$subId"
                val name = sequenceOf(
                    info.displayName?.toString(),
                    info.carrierName?.toString()
                ).mapNotNull { it?.trim() }.firstOrNull { it.isNotEmpty() } ?: "未知"
                val number = normalizePhone(info.number)
                    ?: lineNumberForSub(context, subId)
                SimInfo(subId, slotLabel, name, number)
            }
        } catch (_: SecurityException) {
            SimInfo(subId, "sub:$subId", "权限不足", null)
        } catch (_: Exception) {
            SimInfo(subId, "sub:$subId", "读取失败", null)
        }
    }

    fun allLineNumbers(context: Context): List<String> {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return emptyList()
        }
        return try {
            val sm = context.getSystemService(SubscriptionManager::class.java)
            sm?.activeSubscriptionInfoList
                ?.mapNotNull { normalizePhone(it.number) }
                ?.distinct()
                .orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun lineNumberForSub(context: Context, subId: Int): String? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_NUMBERS)
                    != PackageManager.PERMISSION_GRANTED
                ) {
                    return null
                }
            }
            val tm = context.getSystemService(TelephonyManager::class.java)
                ?.createForSubscriptionId(subId)
            normalizePhone(tm?.line1Number)
        } catch (_: Exception) {
            null
        }
    }

    private fun guessAnyLineNumber(context: Context): String? {
        return allLineNumbers(context).firstOrNull()
    }

    fun normalizePhone(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val digits = raw.filter { it.isDigit() }
        if (digits.length >= 11) {
            val last11 = digits.takeLast(11)
            if (last11.matches(Regex("1[3-9]\\d{9}"))) return last11
        }
        if (digits.matches(Regex("1[3-9]\\d{9}"))) return digits
        return raw.trim().takeIf { it.any { ch -> ch.isDigit() } }
    }

    private fun readSubscriptionId(intent: Intent): Int? {
        val keys = listOf(
            "subscription",
            "android.telephony.extra.SUBSCRIPTION_INDEX",
            SubscriptionManager.EXTRA_SUBSCRIPTION_INDEX
        )
        for (key in keys) {
            if (intent.hasExtra(key)) {
                val value = intent.getIntExtra(key, -1)
                if (value >= 0) return value
            }
        }
        val asLong = intent.getLongExtra("subscription", -1L)
        if (asLong >= 0) return asLong.toInt()
        return null
    }
}
