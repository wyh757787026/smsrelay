package com.handleapp.smsrelay

data class MatchResult(
    val matched: Boolean,
    val matchedKeyword: String? = null,
    val code: String? = null,
    val phone: String? = null,
    val reason: String = ""
)

object SmsMatcher {
    private val otpHintRegex = Regex(
        "(验证码|校验码|动态码|确认码|security\\s*code|verification\\s*code)",
        RegexOption.IGNORE_CASE
    )
    private val codeRegex = Regex("(?<!\\d)(\\d{4,8})(?!\\d)")
    private val phoneRegex = Regex("(?:\\+?86[-\\s]?)?(1[3-9]\\d{9})")
    private val brandRegex = Regex("【([^】]{1,20})】")

    fun match(
        body: String,
        keywordGroups: List<List<String>>,
        otpEnabled: Boolean
    ): MatchResult {
        val text = body.trim()
        if (text.isEmpty()) {
            return MatchResult(matched = false, reason = "空短信")
        }

        if (text.contains("短信命中") || text.contains("← 通知:")) {
            return MatchResult(matched = false, reason = "忽略本机命中通知")
        }

        val groups = keywordGroups
            .map { group -> group.map { it.trim() }.filter { it.isNotEmpty() }.distinct() }
            .filter { it.isNotEmpty() }

        val groupHits = mutableListOf<String>()
        val missingGroups = mutableListOf<String>()
        for (group in groups) {
            val hit = group.firstOrNull { text.contains(it, ignoreCase = true) }
            if (hit != null) {
                groupHits.add(hit)
            } else {
                missingGroups.add(group.joinToString("|"))
            }
        }

        if (missingGroups.isNotEmpty()) {
            return MatchResult(
                matched = false,
                phone = extractPhone(text),
                reason = "关键词组未齐缺:${missingGroups.joinToString(",")}"
            )
        }

        val brand = brandRegex.find(text)?.groupValues?.getOrNull(1)?.trim()
            ?.takeIf { it.isNotEmpty() }
        val sourceName = groupHits.firstOrNull() ?: brand
        val phone = extractPhone(text)

        var code: String? = null
        if (otpEnabled && otpHintRegex.containsMatchIn(text)) {
            code = extractCode(text, phone)
        }

        val groupsOk = groups.isEmpty() || groupHits.size == groups.size
        val groupsDesc = if (groupHits.isEmpty()) null else groupHits.joinToString("&")

        return when {
            code != null && groupsOk && (groups.isNotEmpty() || brand != null) -> MatchResult(
                matched = true,
                matchedKeyword = sourceName,
                code = code,
                phone = phone,
                reason = buildString {
                    append("验证码")
                    if (sourceName != null) append("+信源:$sourceName")
                    if (groupsDesc != null) append("+组:$groupsDesc")
                }
            )
            // 无验证码：必须配置并命中全部关键词组
            groups.isNotEmpty() && groupsOk -> MatchResult(
                matched = true,
                matchedKeyword = sourceName,
                code = null,
                phone = phone,
                reason = "组:$groupsDesc"
            )
            code != null && groups.isEmpty() -> MatchResult(
                matched = true,
                matchedKeyword = brand,
                code = code,
                phone = phone,
                reason = "验证码(无关键词组)"
            )
            else -> MatchResult(matched = false, phone = phone, reason = "未命中")
        }
    }

    fun match(body: String, prefs: Prefs): MatchResult =
        match(body, prefs.keywordGroups, prefs.otpEnabled)

    fun extractPhone(text: String): String? {
        return phoneRegex.find(text)?.groupValues?.getOrNull(1)
    }

    /** 从正文/【品牌】/已知词中解析信源名 */
    fun extractSourceName(text: String, keywords: List<String> = emptyList()): String? {
        val body = text.trim()
        if (body.isEmpty()) return null
        keywords.firstOrNull { it.isNotBlank() && body.contains(it, ignoreCase = true) }
            ?.let { return it }
        brandRegex.find(body)?.groupValues?.getOrNull(1)?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { return it }
        return knownSources.firstOrNull { body.contains(it) }
    }

    /** 小米等多条短信合并通知的摘要前缀，如 `[3条]…，验证码…` */
    private val inboxSummaryPrefix = Regex(
        """\[\d+条]\s*[…\.．…]{0,6}\s*[,，]?\s*"""
    )
    private val leadingEllipsis = Regex(
        """^[…\.．…]{1,6}\s*[,，]?\s*"""
    )

    fun looksTruncatedNotifyText(text: String): Boolean {
        val t = text.trim()
        return t.contains(Regex("""\[\d+条]""")) ||
            leadingEllipsis.containsMatchIn(t.lineSequence().firstOrNull().orEmpty()) ||
            t.lineSequence().any { inboxSummaryPrefix.containsMatchIn(it) }
    }

    private fun stripNotifyJunk(line: String): String {
        var s = line.trim()
        s = inboxSummaryPrefix.replace(s, "")
        s = leadingEllipsis.replace(s, "")
        return s.trim().removePrefix("，").removePrefix(",").trim()
    }

    private val knownSources = listOf(
        "抖音", "小红书", "快手", "微博", "淘宝", "京东", "拼多多", "美团", "支付宝", "微信", "猪八戒"
    )

    private fun isBareSourceTitle(line: String, sourceHint: String?): Boolean {
        val t = line.trim()
        if (t.isEmpty() || t.length > 12) return false
        // 保留正文里的【抖音】，只去掉通知栏单独拼上来的裸标题
        if (t.startsWith("【") && t.endsWith("】")) return false
        val names = buildList {
            sourceHint?.takeIf { it.isNotBlank() }?.let { add(it) }
            addAll(knownSources)
        }.distinct()
        return names.any { t.equals(it, ignoreCase = true) }
    }

    /** 去掉误拼在正文前的裸信源名，如 `抖音:` / `抖音：【抖音】…`（保留【抖音】正文） */
    private fun stripLeadingBareSource(text: String, sourceHint: String?): String {
        var s = text.trim()
        val names = buildList {
            sourceHint?.takeIf { it.isNotBlank() }?.let { add(it) }
            addAll(knownSources)
        }.distinct().sortedByDescending { it.length }
        for (name in names) {
            if (s.equals(name, ignoreCase = true)) return ""
            // 覆盖：抖音:【抖音】… / 抖音：正文 / 抖音 正文 / 抖音【抖音】
            if (s.length > name.length && s.regionMatches(0, name, 0, name.length, ignoreCase = true)) {
                var i = name.length
                while (i < s.length && s[i].isWhitespace()) i++
                if (i < s.length && s[i] in charArrayOf(':', '：', '-', '—', '|', '｜')) {
                    i++
                    while (i < s.length && s[i].isWhitespace()) i++
                }
                // 裸标题后直接跟【或正文
                if (i < s.length && (s[i] == '【' || s[i].isLetterOrDigit() || s[i].code > 127)) {
                    s = s.substring(i).trim()
                    break
                }
            }
        }
        return s
    }

    /**
     * 整理短信正文：去掉通知汇总前缀/裸信源标题，合并重复内容。
     * 注意：【抖音】属于短信原文，会保留。
     */
    fun normalizeSmsBody(raw: String, sourceHint: String? = null): String {
        val text = raw.replace("\r\n", "\n").trim()
        if (text.isEmpty()) return text

        // 逐行清理：标题在首行时，`[3条]` 常在第二行，不能只 strip 全文开头
        val parts = text.split('\n')
            .map { stripNotifyJunk(it) }
            .filter { it.isNotEmpty() }
        if (parts.isEmpty()) return stripNotifyJunk(text)

        val source = sourceHint?.takeIf { it.isNotBlank() }
            ?: extractSourceName(parts.joinToString("\n"))
        val filtered = parts.filterIndexed { index, line ->
            if (index == 0 && isBareSourceTitle(line, source)) {
                return@filterIndexed false
            }
            if (index == 0 && parts.drop(1).any { it.contains(line) && it.length > line.length }) {
                return@filterIndexed false
            }
            true
        }.ifEmpty { parts }

        val merged = when {
            filtered.size == 1 -> filtered[0]
            filtered.all { line ->
                val longest = filtered.maxByOrNull { it.length }!!
                longest.contains(line) || line.contains(longest)
            } -> filtered.maxByOrNull { it.length }!!
            else -> filtered.joinToString("\n")
        }
        return stripLeadingBareSource(merged, source)
    }

    private fun extractCode(text: String, phone: String?): String? {
        val candidates = codeRegex.findAll(text).map { it.groupValues[1] }.toList()
        if (candidates.isEmpty()) return null
        val usable = candidates.filter { candidate ->
            phone == null || !phone.contains(candidate)
        }.ifEmpty { candidates }
        return usable.firstOrNull { it.length == 6 }
            ?: usable.firstOrNull { it.length == 4 }
            ?: usable.firstOrNull()
    }
}
