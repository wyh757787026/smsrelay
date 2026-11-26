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

    /** 与桌面预约一致的本机手机号（上报按此匹配） */
    var reportPhone: String
        get() = sp.getString(KEY_REPORT_PHONE, "") ?: ""
        set(value) = sp.edit().putString(KEY_REPORT_PHONE, value.trim()).apply()

    var apiReportEnabled: Boolean
        get() = sp.getBoolean(KEY_API_REPORT, true)
        set(value) = sp.edit().putBoolean(KEY_API_REPORT, value).apply()

    var webhookUrl: String
        get() = sp.getString(KEY_WEBHOOK, "") ?: ""
        set(value) = sp.edit().putString(KEY_WEBHOOK, value.trim()).apply()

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
        private const val KEY_API_REPORT = "api_report_enabled"
        private const val KEY_WEBHOOK = "webhook_url"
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
