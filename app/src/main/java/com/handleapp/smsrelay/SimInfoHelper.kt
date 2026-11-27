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
    val phoneNumber: String? = null,
    /** 0=卡1，1=卡2；未知为 null */
    val slotIndex: Int? = null
) {
    fun summary(): String {
        val name = displayName.ifBlank { "未知卡名" }
        val phone = phoneNumber?.takeIf { it.isNotBlank() }
        val base = if (subscriptionId == null && slotIndex == null) {
            "未知SIM · $name"
        } else {
            "$slotLabel · $name"
        }
        return if (phone != null) "$base · $phone" else base
    }
}

object SimInfoHelper {
    fun fromIntent(context: Context, intent: Intent): SimInfo {
        val raw = readSubscriptionIdRaw(intent)
        if (raw != null && raw >= 0) {
            val bySub = fromSubscriptionId(context, raw)
            if (bySub.slotIndex != null) return bySub
            // 联发科/小米有时把 phoneId/slot 塞进 subscription
            simBySlot(context, raw)?.let { return it }
        }
        val slot = slotOrPhoneIdFromIntent(intent)
        if (slot != null) {
            simBySlot(context, slot)?.let { return it }
            subIdForSlot(context, slot)?.let { return fromSubscriptionId(context, it) }
        }
        return fromSubscriptionId(context, raw)
    }

    fun fromSubscriptionId(context: Context, subId: Int?): SimInfo {
        if (subId == null || subId < 0) {
            return SimInfo(null, "未知SIM", "未知", null)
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
                SimInfo(subId, "sub:$subId", "未知", null, null)
            } else {
                val slot = info.simSlotIndex.takeIf { it >= 0 }
                val slotLabel = if (slot != null) "卡${slot + 1}" else "sub:$subId"
                val name = sequenceOf(
                    info.displayName?.toString(),
                    info.carrierName?.toString()
                ).mapNotNull { it?.trim() }.firstOrNull { it.isNotEmpty() } ?: "未知"
                val number = normalizePhone(info.number)
                    ?: lineNumberForSub(context, subId)
                SimInfo(subId, slotLabel, name, number, slot)
            }
        } catch (_: SecurityException) {
            SimInfo(subId, "sub:$subId", "权限不足", null, null)
        } catch (_: Exception) {
            SimInfo(subId, "sub:$subId", "读取失败", null, null)
        }
    }

    fun slotIndexFromSubId(context: Context, subId: Int?): Int? {
        if (subId == null || subId < 0) return null
        return fromSubscriptionId(context, subId).slotIndex
    }

    fun slotIndexFromLabel(label: String?): Int? {
        if (label.isNullOrBlank()) return null
        val t = label.trim().uppercase()
        return when {
            t.contains("卡1") || t.contains("SIM1") || t == "1" -> 0
            t.contains("卡2") || t.contains("SIM2") || t == "2" -> 1
            else -> null
        }
    }

    fun listActiveSims(context: Context): List<SimInfo> {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return emptyList()
        }
        return try {
            val sm = context.getSystemService(SubscriptionManager::class.java)
            sm?.activeSubscriptionInfoList
                .orEmpty()
                .sortedBy { it.simSlotIndex }
                .map { info ->
                    val slot = info.simSlotIndex
                    val slotLabel = if (slot >= 0) "卡${slot + 1}" else "未知卡"
                    val name = sequenceOf(
                        info.displayName?.toString(),
                        info.carrierName?.toString()
                    ).mapNotNull { it?.trim() }.firstOrNull { it.isNotEmpty() } ?: "未知运营商"
                    val number = normalizePhone(info.number)
                        ?: lineNumberForSub(context, info.subscriptionId)
                    SimInfo(info.subscriptionId, slotLabel, name, number, slot.takeIf { it >= 0 })
                }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun simBySlot(context: Context, slotIndex: Int): SimInfo? {
        return listActiveSims(context).firstOrNull { it.slotIndex == slotIndex }
    }

    fun subIdForSlot(context: Context, slotIndex: Int): Int? {
        return listActiveSims(context).firstOrNull { it.slotIndex == slotIndex }?.subscriptionId
    }

    fun allLineNumbers(context: Context): List<String> {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return emptyList()
        }
        val out = linkedSetOf<String>()
        for (sim in listActiveSims(context)) {
            sim.phoneNumber?.let { out.add(it) }
        }
        try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_NUMBERS)
                == PackageManager.PERMISSION_GRANTED
            ) {
                val tm = context.getSystemService(TelephonyManager::class.java)
                normalizePhone(tm?.line1Number)?.let { out.add(it) }
            }
        } catch (_: Exception) {
        }
        return out.toList()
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

    fun slotOrPhoneIdFromIntent(intent: Intent): Int? {
        val keys = listOf(
            "slot",
            "slot_id",
            "phone",
            "phone_id",
            "android.telephony.extra.SLOT_INDEX",
            "simId",
            "sim_id"
        )
        for (key in keys) {
            if (!intent.hasExtra(key)) continue
            val v = intent.getIntExtra(key, -1)
            if (v >= 0) return v
        }
        return null
    }

    fun readSubscriptionIdRaw(intent: Intent): Int? {
        val subKeys = listOf(
            "subscription",
            "android.telephony.extra.SUBSCRIPTION_INDEX",
            SubscriptionManager.EXTRA_SUBSCRIPTION_INDEX,
            "sub_id"
        )
        for (key in subKeys) {
            if (!intent.hasExtra(key)) continue
            val value = intent.getIntExtra(key, -1)
            if (value >= 0) return value
        }
        val asLong = intent.getLongExtra("subscription", -1L)
        if (asLong >= 0) return asLong.toInt()
        return null
    }

    /**
     * 从短信通知 extras 解析收信卡。
     * 小米折叠验证码通知右上角灰色「1/2」卡角标，通常对应 1-based 卡序号。
     */
    fun fromNotifyExtras(context: Context, extras: android.os.Bundle?): SimInfo? {
        if (extras == null) return null
        dumpNotifyExtrasForSim(extras)

        // 1) 明确的 subscriptionId
        for (key in SUB_ID_KEYS) {
            readIntLoose(extras, key)?.let { v ->
                val bySub = fromSubscriptionId(context, v)
                if (bySub.slotIndex != null) return bySub
            }
        }

        // 2) 0-based slot / phoneId
        for (key in SLOT0_KEYS) {
            readIntLoose(extras, key)?.let { v ->
                if (v in 0..1) simBySlot(context, v)?.let { return it }
            }
        }

        // 3) 1-based 卡角标（界面显示「1」「2」）
        for (key in SLOT1_KEYS) {
            readIntLoose(extras, key)?.let { v ->
                val slot0 = when (v) {
                    1 -> 0
                    2 -> 1
                    0, 1 -> v // 有的机型仍给 0/1
                    else -> null
                }
                if (slot0 != null) simBySlot(context, slot0)?.let { return it }
            }
        }

        // 4) 扫遍所有 int：key 名像卡槽且值是 1/2 或 0/1
        for (key in extras.keySet().orEmpty()) {
            val lk = key.lowercase()
            if (!lk.contains("sim") && !lk.contains("slot") && !lk.contains("card") &&
                !lk.contains("sub") && !lk.contains("phone")
            ) {
                continue
            }
            val v = readIntLoose(extras, key) ?: continue
            when (v) {
                1, 2 -> {
                    // 优先按 1-based 卡角标理解
                    simBySlot(context, v - 1)?.let { return it }
                }
                0 -> simBySlot(context, 0)?.let { return it }
                else -> {
                    val bySub = fromSubscriptionId(context, v)
                    if (bySub.slotIndex != null) return bySub
                }
            }
        }

        // 5) miui.focus.param JSON（折叠验证码）
        parseFocusParamSim(context, extras.getString("miui.focus.param"))?.let { return it }

        // 6) 角标有时塞在 info/subText，内容就是「1」或「2」
        for (key in listOf(
            android.app.Notification.EXTRA_INFO_TEXT,
            android.app.Notification.EXTRA_SUB_TEXT,
            android.app.Notification.EXTRA_SUMMARY_TEXT,
            "android.infoText",
            "sim_name",
            "simName"
        )) {
            val t = extras.getCharSequence(key)?.toString()?.trim().orEmpty()
            when (t) {
                "1" -> simBySlot(context, 0)?.let { return it }
                "2" -> simBySlot(context, 1)?.let { return it }
            }
            slotIndexFromLabel(t)?.let { s -> simBySlot(context, s)?.let { return it } }
        }

        // 7) 文案 / 显示名
        val texts = listOf(
            extras.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString(),
            extras.getCharSequence(android.app.Notification.EXTRA_SUB_TEXT)?.toString(),
            extras.getCharSequence(android.app.Notification.EXTRA_INFO_TEXT)?.toString(),
            extras.getCharSequence(android.app.Notification.EXTRA_SUMMARY_TEXT)?.toString(),
            extras.getString("miui.focus.param")
        )
        for (t in texts) {
            val slot = slotIndexFromLabel(t)
            if (slot != null) simBySlot(context, slot)?.let { return it }
        }
        val blob = texts.filterNotNull().joinToString(" ")
        if (blob.isNotBlank()) {
            for (sim in listActiveSims(context)) {
                val name = sim.displayName.trim()
                if (name.length >= 2 && blob.contains(name)) return sim
            }
        }
        return null
    }

    private fun parseFocusParamSim(context: Context, raw: String?): SimInfo? {
        if (raw.isNullOrBlank()) return null
        return try {
            val obj = org.json.JSONObject(raw)
            for (key in listOf(
                "simSlot", "slot", "slotId", "simId", "sim_id", "card", "cardIndex",
                "subId", "subscriptionId", "sim"
            )) {
                if (!obj.has(key)) continue
                val v = obj.optInt(key, -1)
                if (v < 0) continue
                when (v) {
                    1, 2 -> simBySlot(context, v - 1)?.let { return it }
                    0, 1 -> simBySlot(context, v)?.let { return it }
                    else -> {
                        val bySub = fromSubscriptionId(context, v)
                        if (bySub.slotIndex != null) return bySub
                    }
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun readIntLoose(extras: android.os.Bundle, key: String): Int? {
        if (!extras.containsKey(key)) return null
        return try {
            when (val v = extras.get(key)) {
                is Int -> v
                is Long -> v.toInt()
                is String -> v.trim().toIntOrNull()
                is Number -> v.toInt()
                else -> extras.getInt(key, -1).takeIf { it >= 0 || extras.containsKey(key) }
            }?.takeIf { it >= 0 }
        } catch (_: Exception) {
            null
        }
    }

    private fun dumpNotifyExtrasForSim(extras: android.os.Bundle) {
        val keys = extras.keySet().orEmpty().sorted()
        android.util.Log.i(
            "SimInfoHelper",
            "notifyExtraKeys=${keys.joinToString()}"
        )
        for (k in keys) {
            val lk = k.lowercase()
            if (lk.contains("sim") || lk.contains("slot") || lk.contains("sub") ||
                lk.contains("card") || lk.contains("phone") || lk.contains("miui") ||
                lk.contains("verify") || lk.contains("focus")
            ) {
                android.util.Log.i("SimInfoHelper", "notifyExtra[$k]=${extras.get(k)}")
            }
        }
    }

    private val SUB_ID_KEYS = listOf(
        "subscription",
        "android.telephony.extra.SUBSCRIPTION_INDEX",
        SubscriptionManager.EXTRA_SUBSCRIPTION_INDEX,
        "sub_id",
        "subId",
        "subscription_id",
        "subscriptionId"
    )

    private val SLOT0_KEYS = listOf(
        "slot",
        "slot_id",
        "slotId",
        "slotIdx",
        "simSlot",
        "sim_slot",
        "phone",
        "phone_id",
        "phoneId",
        "android.telephony.extra.SLOT_INDEX"
    )

    /** 小米通知卡角标等多用 1/2 表示卡1/卡2 */
    private val SLOT1_KEYS = listOf(
        "sim_id",
        "simId",
        "sim_index",
        "simIndex",
        "card_id",
        "cardId",
        "card_index",
        "cardIndex",
        "sim_slot_id",
        "miui_sim_id",
        "miui.sim_id",
        "miui.sms_sim_id",
        "sms_sim_id",
        "sms_sim_slot",
        "simnum",
        "simNum"
    )
}
