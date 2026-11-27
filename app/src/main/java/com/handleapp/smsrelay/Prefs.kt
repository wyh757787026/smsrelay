package com.handleapp.smsrelay

import android.content.Context
import android.content.SharedPreferences

class Prefs(context: Context) {
    private val sp: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var baseUrl: String
        get() = sp.getString(KEY_BASE_URL, SmsApiClient.DEFAULT_BASE_URL)
            ?: SmsApiClient.DEFAULT_BASE_URL
        set(value) {
            val v = value.trim().ifBlank { SmsApiClient.DEFAULT_BASE_URL }
            sp.edit().putString(KEY_BASE_URL, v).apply()
        }

    /** 未知卡槽时的兜底号（兼容旧配置） */
    var reportPhone: String
        get() = sp.getString(KEY_REPORT_PHONE, "") ?: ""
        set(value) = sp.edit().putString(KEY_REPORT_PHONE, value.trim()).apply()

    /** 手动配置的卡1 / 卡2 上报手机号 */
    var sim1Phone: String
        get() = sp.getString(KEY_SIM1_PHONE, "") ?: ""
        set(value) = sp.edit().putString(KEY_SIM1_PHONE, value.trim()).apply()

    var sim2Phone: String
        get() = sp.getString(KEY_SIM2_PHONE, "") ?: ""
        set(value) = sp.edit().putString(KEY_SIM2_PHONE, value.trim()).apply()

    fun phoneForSlot(slotIndex: Int?): String? {
        return when (slotIndex) {
            0 -> sim1Phone.trim().ifBlank { null }
            1 -> sim2Phone.trim().ifBlank { null }
            else -> null
        }
    }

    var sim1SubId: Int
        get() = sp.getInt(KEY_SIM1_SUB_ID, -1)
        set(value) = sp.edit().putInt(KEY_SIM1_SUB_ID, value).apply()

    var sim2SubId: Int
        get() = sp.getInt(KEY_SIM2_SUB_ID, -1)
        set(value) = sp.edit().putInt(KEY_SIM2_SUB_ID, value).apply()

    /** 按系统 subscriptionId 取手动配置的卡号（比 slot 更稳） */
    fun phoneForSubId(subId: Int?): String? {
        if (subId == null || subId < 0) return null
        return when (subId) {
            sim1SubId -> sim1Phone.trim().ifBlank { null }
            sim2SubId -> sim2Phone.trim().ifBlank { null }
            else -> null
        }
    }

    fun syncSubIdsFromSystem(sims: List<SimInfo>) {
        var s1 = -1
        var s2 = -1
        for (sim in sims) {
            val sub = sim.subscriptionId ?: continue
            when (sim.slotIndex) {
                0 -> s1 = sub
                1 -> s2 = sub
            }
        }
        if (s1 >= 0) sim1SubId = s1
        if (s2 >= 0) sim2SubId = s2
    }

    /** 清除按信源猜卡的缓存（双卡同信源会误判） */
    fun clearSourceSubMap() {
        sp.edit().remove(KEY_SOURCE_SUB_MAP).apply()
    }

    var apiReportEnabled: Boolean
        get() = sp.getBoolean(KEY_API_REPORT, true)
        set(value) = sp.edit().putBoolean(KEY_API_REPORT, value).apply()

    var listeningEnabled: Boolean
        get() = sp.getBoolean(KEY_LISTENING, true)
        set(value) = sp.edit().putBoolean(KEY_LISTENING, value).apply()

    var otpEnabled: Boolean
        get() = sp.getBoolean(KEY_OTP, true)
        set(value) = sp.edit().putBoolean(KEY_OTP, value).apply()

    /**
     * 关键词组：组内为或关系，组间为且关系。
     * 文本格式：每行一组，组内用 | 分隔（兼容逗号、顿号、/）。
     */
    var keywordGroups: List<List<String>>
        get() {
            ensureKeywordGroupsMigrated()
            val raw = sp.getString(KEY_KEYWORD_GROUPS, DEFAULT_KEYWORD_GROUPS)
                ?: DEFAULT_KEYWORD_GROUPS
            return parseGroups(raw)
        }
        set(value) {
            sp.edit().putString(KEY_KEYWORD_GROUPS, groupsToStored(value)).apply()
        }

    /** 所有组关键词展平（用于信源名识别等） */
    val allKeywords: List<String>
        get() = keywordGroups.flatten().distinct()

    var keywordGroupsText: String
        get() {
            ensureKeywordGroupsMigrated()
            return sp.getString(KEY_KEYWORD_GROUPS, DEFAULT_KEYWORD_GROUPS)
                ?: DEFAULT_KEYWORD_GROUPS
        }
        set(value) {
            keywordGroups = parseGroups(value)
        }

    var lastSmsId: Long
        get() = sp.getLong(KEY_LAST_SMS_ID, 0L)
        set(value) = sp.edit().putLong(KEY_LAST_SMS_ID, value).apply()

    private fun ensureKeywordGroupsMigrated() {
        if (sp.contains(KEY_KEYWORD_GROUPS)) return
        val orRaw = sp.getString(KEY_KEYWORDS, null)
        val andRaw = sp.getString(KEY_AND_KEYWORDS, null)
        val groups = mutableListOf<List<String>>()
        val orList = orRaw?.let { parseLines(it) }.orEmpty()
        if (orList.isNotEmpty()) groups.add(orList)
        parseLines(andRaw.orEmpty()).forEach { kw ->
            groups.add(listOf(kw))
        }
        val stored = if (groups.isEmpty()) DEFAULT_KEYWORD_GROUPS else groupsToStored(groups)
        sp.edit()
            .putString(KEY_KEYWORD_GROUPS, stored)
            .remove(KEY_KEYWORDS)
            .remove(KEY_AND_KEYWORDS)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "sms_relay_prefs"
        private const val KEY_BASE_URL = "base_url"
        private const val KEY_REPORT_PHONE = "report_phone"
        private const val KEY_SIM1_PHONE = "sim1_phone"
        private const val KEY_SIM2_PHONE = "sim2_phone"
        private const val KEY_SIM1_SUB_ID = "sim1_sub_id"
        private const val KEY_SIM2_SUB_ID = "sim2_sub_id"
        private const val KEY_SOURCE_SUB_MAP = "source_sub_map"
        private const val KEY_API_REPORT = "api_report_enabled"
        private const val KEY_LISTENING = "listening_enabled"
        private const val KEY_OTP = "otp_enabled"
        private const val KEY_KEYWORDS = "keywords"
        private const val KEY_AND_KEYWORDS = "and_keywords"
        private const val KEY_KEYWORD_GROUPS = "keyword_groups"
        private const val KEY_LAST_SMS_ID = "last_sms_id"
        const val DEFAULT_KEYWORD_GROUPS = "抖音|小红书"

        private val groupSplitRegex = Regex("[,|、/]+")

        fun parseGroups(raw: String): List<List<String>> =
            raw.split('\n')
                .map { line ->
                    line.split(groupSplitRegex)
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .distinct()
                }
                .filter { it.isNotEmpty() }

        fun groupsToStored(groups: List<List<String>>): String =
            groups.map { group ->
                group.map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString("|")
            }.filter { it.isNotEmpty() }.joinToString("\n")

        private fun parseLines(raw: String): List<String> =
            raw.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
    }
}
