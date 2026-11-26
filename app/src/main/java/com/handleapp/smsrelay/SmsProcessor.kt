package com.handleapp.smsrelay

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.concurrent.atomic.AtomicInteger

object SmsProcessor {
    private const val TAG = "SmsProcessor"
    private val mainHandler = Handler(Looper.getMainLooper())

    fun handle(
        context: Context,
        from: String,
        body: String,
        simSummary: String,
        slotLabel: String = "收件箱",
        simPhone: String? = null,
        remarkBody: String? = null,
        asyncFinish: (() -> Unit)? = null
    ) {
        val prefs = Prefs(context)
        if (!prefs.listeningEnabled) {
            Log.d(TAG, "listening disabled")
            asyncFinish?.invoke()
            return
        }

        val match = SmsMatcher.match(body, prefs)
        if (!match.matched) {
            Log.d(TAG, "no match: $from / ${body.take(40)}")
            asyncFinish?.invoke()
            return
        }

        val sourceName = match.matchedKeyword?.takeIf { it.isNotBlank() }
            ?: SmsMatcher.extractSourceName(body, prefs.allKeywords)
            ?: ""
        // 通知标题仅用于匹配；上报优先用无标题正文，再尝试收件箱完整短信
        val remarkSeed = remarkBody?.takeIf { it.isNotBlank() } ?: body

        // 通知往往早于收件箱落库；截断文案时短延迟重试找回完整短信
        resolveRemarkBody(context, remarkSeed, match.code) { rawBody ->
            val cleanBody = SmsMatcher.normalizeSmsBody(rawBody, sourceName)
            continueHandle(
                context = context,
                prefs = prefs,
                from = from,
                body = body,
                cleanBody = cleanBody,
                sourceName = sourceName,
                match = match,
                simSummary = simSummary,
                slotLabel = slotLabel,
                simPhone = simPhone,
                asyncFinish = asyncFinish
            )
        }
    }

    private fun resolveRemarkBody(
        context: Context,
        notifyBody: String,
        code: String?,
        attempt: Int = 0,
        onDone: (String) -> Unit
    ) {
        val appCtx = context.applicationContext
        val truncated = SmsMatcher.looksTruncatedNotifyText(notifyBody)
        val fromInbox = SmsInboxReader.findFullBody(appCtx, code, notifyBody)
        if (fromInbox != null) {
            val inboxBetter = !SmsMatcher.looksTruncatedNotifyText(fromInbox) &&
                (truncated || fromInbox.length > SmsMatcher.normalizeSmsBody(notifyBody).length + 8)
            if (inboxBetter) {
                Log.i(TAG, "remark from inbox attempt=$attempt len=${fromInbox.length}")
                onDone(fromInbox)
                return
            }
        }
        // 通知早于落库：截断时多等一会再读收件箱（最长约 4s）
        if (truncated && attempt < 8) {
            val delayMs = 500L
            mainHandler.postDelayed({
                resolveRemarkBody(appCtx, notifyBody, code, attempt + 1, onDone)
            }, delayMs)
            return
        }
        if (truncated) {
            Log.w(TAG, "remark still truncated after retries")
        }
        onDone(fromInbox ?: notifyBody)
    }

    private fun continueHandle(
        context: Context,
        prefs: Prefs,
        from: String,
        body: String,
        cleanBody: String,
        sourceName: String,
        match: MatchResult,
        simSummary: String,
        slotLabel: String,
        simPhone: String?,
        asyncFinish: (() -> Unit)?
    ) {
        val phone = match.phone
            ?: SmsMatcher.extractPhone(cleanBody)
            ?: SmsMatcher.extractPhone(body)
            ?: prefs.reportPhone.trim().ifBlank { null }
            ?: SimInfoHelper.normalizePhone(simPhone)
            ?: SimInfoHelper.allLineNumbers(context).firstOrNull()

        // 按 手机号+验证码 去重，120 秒内只提交一次
        if (EventStore.shouldSkipDuplicate(phone, match.code, cleanBody)) {
            Log.d(TAG, "duplicate skipped phone=$phone code=${match.code}")
            asyncFinish?.invoke()
            return
        }

        Log.i(
            TAG,
            "HIT source=$sourceName code=${match.code} phone=$phone from=$from remark=${cleanBody.take(60)}"
        )

        val notifyContent = buildString {
            if (match.code != null) append("验证码 ${match.code}")
            else append(match.reason)
            if (!phone.isNullOrBlank()) append(" · $phone")
            if (sourceName.isNotBlank()) append(" · $sourceName")
            append(" ← $from")
        }

        NotifyHelper.showHit(
            context,
            title = "短信命中 · $slotLabel",
            content = notifyContent
        )

        val results = mutableListOf<String>()
        val pending = AtomicInteger(0)
        fun finishOne(label: String, detail: String) {
            synchronized(results) {
                results.add("$label:$detail")
            }
            if (pending.decrementAndGet() <= 0) {
                EventStore.add(
                    context,
                    RelayEvent(
                        timeMs = System.currentTimeMillis(),
                        from = from,
                        body = cleanBody,
                        simSummary = simSummary,
                        reason = match.reason,
                        code = match.code,
                        phone = phone,
                        sourceName = sourceName,
                        webhookResult = results.joinToString(" | ")
                    )
                )
                asyncFinish?.invoke()
            }
        }

        var jobs = 0
        val canApi = prefs.apiReportEnabled
        val canWebhook = prefs.webhookUrl.isNotBlank()
        if (canApi) jobs++
        if (canWebhook) jobs++
        if (jobs == 0) {
            EventStore.add(
                context,
                RelayEvent(
                    timeMs = System.currentTimeMillis(),
                    from = from,
                    body = cleanBody,
                    simSummary = simSummary,
                    reason = match.reason,
                    code = match.code,
                    phone = phone,
                    sourceName = sourceName,
                    webhookResult = "未启用API上报且未配置Webhook"
                )
            )
            asyncFinish?.invoke()
            return
        }
        pending.set(jobs)

        if (canApi) {
            when {
                phone.isNullOrBlank() -> finishOne("API", "失败:未识别到手机号")
                match.code.isNullOrBlank() -> finishOne("API", "失败:未识别到验证码数字")
                sourceName.isBlank() -> finishOne("API", "失败:未匹配到关键词/信源")
                else -> SmsApiClient.submitAsync(
                    baseUrl = prefs.baseUrl,
                    phone = phone,
                    codeText = match.code,
                    sourceName = sourceName,
                    remark = cleanBody
                ) { r -> finishOne("API", r.summary) }
            }
        }

        if (canWebhook) {
            val text = WebhookClient.buildMessage(
                simSummary = simSummary,
                from = from,
                reason = match.reason,
                code = match.code,
                phone = phone,
                body = cleanBody
            )
            WebhookClient.postAsync(prefs.webhookUrl, text) { result ->
                finishOne("飞书", result)
            }
        }
    }
}
