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
        simSlotIndex: Int? = null,
        subscriptionId: Int? = null,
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
        val remarkSeed = remarkBody?.takeIf { it.isNotBlank() } ?: body
        // 只用本条短信真实 subscription/slot，绝不按信源名猜卡（猪八戒等双卡都会收到）
        val initialSub = subscriptionId
        val initialSlot = simSlotIndex
            ?: SimInfoHelper.slotIndexFromLabel(slotLabel)
            ?: SimInfoHelper.slotIndexFromSubId(context, initialSub)

        // 通知往往早于收件箱落库；多轮重试拿 sub_id，避免错用卡1号码
        resolveRemarkAndSlot(
            context,
            remarkSeed,
            match.code,
            initialSlot,
            initialSub
        ) { rawBody, slot, inboxSubId ->
            val cleanBody = SmsMatcher.normalizeSmsBody(rawBody, sourceName)
            val subId = inboxSubId ?: initialSub
            val resolvedSim = if (subId != null && subId >= 0) {
                SimInfoHelper.fromSubscriptionId(context, subId)
            } else {
                null
            }
            val finalSlot = slot
                ?: resolvedSim?.slotIndex
                ?: SimInfoHelper.slotIndexFromSubId(context, subId)
            continueHandle(
                context = context,
                prefs = prefs,
                from = from,
                body = body,
                cleanBody = cleanBody,
                sourceName = sourceName,
                match = match,
                simSummary = resolvedSim?.summary() ?: simSummary,
                slotLabel = slotLabelFor(finalSlot, slotLabel),
                simPhone = resolvedSim?.phoneNumber ?: simPhone,
                simSlotIndex = finalSlot,
                subscriptionId = subId ?: resolvedSim?.subscriptionId,
                asyncFinish = asyncFinish
            )
        }
    }

    private fun slotLabelFor(slot: Int?, fallback: String): String {
        return when (slot) {
            0 -> "卡1"
            1 -> "卡2"
            else -> fallback
        }
    }

    private fun resolveRemarkAndSlot(
        context: Context,
        notifyBody: String,
        code: String?,
        initialSlot: Int?,
        initialSubId: Int?,
        attempt: Int = 0,
        onDone: (rawBody: String, slot: Int?, inboxSubId: Int?) -> Unit
    ) {
        val appCtx = context.applicationContext
        val truncated = SmsMatcher.looksTruncatedNotifyText(notifyBody)
        val inboxSms = SmsInboxReader.findFullSms(appCtx, code, notifyBody)
        val inboxSlot = SimInfoHelper.slotIndexFromSubId(appCtx, inboxSms?.subId)
        val slot = inboxSlot ?: initialSlot
        val subId = inboxSms?.subId ?: initialSubId

        if (inboxSms != null) {
            val inboxBetter = !SmsMatcher.looksTruncatedNotifyText(inboxSms.body) &&
                (truncated || inboxSms.body.length > SmsMatcher.normalizeSmsBody(notifyBody).length + 8)
            Log.i(
                TAG,
                "inbox hit attempt=$attempt id=${inboxSms.id} len=${inboxSms.body.length} " +
                    "subId=${inboxSms.subId} slot=$slot inboxBetter=$inboxBetter"
            )
            if (inboxBetter || (inboxSms.subId != null && inboxSms.subId >= 0)) {
                onDone(
                    if (inboxBetter) inboxSms.body else (inboxSms.body.takeIf { it.length >= notifyBody.length } ?: notifyBody),
                    slot,
                    inboxSms.subId
                )
                return
            }
        } else if (attempt == 0 || attempt % 3 == 0) {
            val latest = SmsInboxReader.latest(appCtx, 8)
            Log.w(
                TAG,
                "inbox miss attempt=$attempt code=$code visible=${latest.size} " +
                    latest.joinToString { "#{${it.id}/sub=${it.subId}/${it.body.take(18)}}" }
            )
        }

        // 卡槽未知时短暂重试；验证码短号在小米上可能始终不可见，随后改弹手动选卡
        val needSlot = slot == null && subId == null
        if ((truncated || needSlot) && attempt < 6) {
            mainHandler.postDelayed({
                resolveRemarkAndSlot(
                    appCtx, notifyBody, code, initialSlot, initialSubId, attempt + 1, onDone
                )
            }, 500L)
            return
        }
        if (truncated || needSlot) {
            Log.w(TAG, "give up remark/slot attempt=$attempt slot=$slot subId=$subId")
        }
        onDone(inboxSms?.body ?: notifyBody, slot, subId)
    }

    private fun resolveReportPhone(
        prefs: Prefs,
        context: Context,
        matchPhone: String?,
        cleanBody: String,
        body: String,
        simPhone: String?,
        simSlotIndex: Int?,
        subscriptionId: Int?
    ): String? {
        val bySub = prefs.phoneForSubId(subscriptionId)
        if (!bySub.isNullOrBlank()) {
            Log.i(TAG, "report phone from subId=$subscriptionId → $bySub")
            return bySub
        }
        val slotPhone = prefs.phoneForSlot(simSlotIndex)
        if (!slotPhone.isNullOrBlank()) {
            Log.i(TAG, "report phone from slot=$simSlotIndex → $slotPhone")
            return slotPhone
        }
        // subId 已知但 prefs 未绑定：按系统 slot 再取一次配置
        val slotFromSub = SimInfoHelper.slotIndexFromSubId(context, subscriptionId)
        prefs.phoneForSlot(slotFromSub)?.let {
            Log.i(TAG, "report phone from subId=$subscriptionId slot=$slotFromSub → $it")
            return it
        }
        Log.w(
            TAG,
            "no slot phone yet subId=$subscriptionId slot=$simSlotIndex " +
                "sim1Sub=${prefs.sim1SubId} sim2Sub=${prefs.sim2SubId}"
        )
        val linePhone = SimInfoHelper.normalizePhone(simPhone)
        if (!linePhone.isNullOrBlank() && (simSlotIndex != null || subscriptionId != null)) {
            Log.i(TAG, "report phone from sim line → $linePhone")
            return linePhone
        }
        // 正文号码；双卡都配置且卡槽未知时绝不回落到卡1/默认线路
        return matchPhone
            ?: SmsMatcher.extractPhone(cleanBody)
            ?: SmsMatcher.extractPhone(body)
            ?: onlyConfiguredPhone(prefs)
    }

    private fun onlyConfiguredPhone(prefs: Prefs): String? {
        val p1 = prefs.sim1Phone.trim().ifBlank { null }
        val p2 = prefs.sim2Phone.trim().ifBlank { null }
        return when {
            p1 != null && p2 == null -> p1
            p2 != null && p1 == null -> p2
            else -> null
        }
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
        simSlotIndex: Int?,
        subscriptionId: Int?,
        asyncFinish: (() -> Unit)?
    ) {
        val phone = resolveReportPhone(
            prefs, context, match.phone, cleanBody, body, simPhone, simSlotIndex, subscriptionId
        )

        if (phone.isNullOrBlank()) {
            Log.w(
                TAG,
                "phone missing source=$sourceName code=${match.code} slot=$simSlotIndex " +
                    "subId=$subscriptionId sim1=${prefs.sim1Phone} sim2=${prefs.sim2Phone}"
            )
        }

        if (EventStore.shouldSkipDuplicate(phone, match.code, cleanBody)) {
            Log.d(TAG, "duplicate skipped phone=$phone code=${match.code}")
            asyncFinish?.invoke()
            return
        }

        Log.i(
            TAG,
            "HIT source=$sourceName code=${match.code} phone=$phone slot=$simSlotIndex " +
                "subId=$subscriptionId from=$from remark=${cleanBody.take(60)}"
        )

        // 双卡都配了但读不到卡槽（小米常隐藏验证码短号）：弹通知让用户点选，不瞎猜信源
        if (phone.isNullOrBlank() &&
            !match.code.isNullOrBlank() &&
            sourceName.isNotBlank() &&
            prefs.sim1Phone.isNotBlank() &&
            prefs.sim2Phone.isNotBlank()
        ) {
            val pendingId = "${match.code}_${System.currentTimeMillis()}"
            PendingReportStore.put(
                PendingReport(
                    id = pendingId,
                    from = from,
                    cleanBody = cleanBody,
                    sourceName = sourceName,
                    code = match.code,
                    reason = match.reason,
                    simSummary = simSummary
                )
            )
            NotifyHelper.showPickSim(context, pendingId, match.code, sourceName)
            EventStore.add(
                context,
                RelayEvent(
                    timeMs = System.currentTimeMillis(),
                    from = from,
                    body = cleanBody,
                    simSummary = simSummary,
                    reason = match.reason,
                    code = match.code,
                    phone = null,
                    sourceName = sourceName,
                    webhookResult = "等待手动选择卡1/卡2"
                )
            )
            asyncFinish?.invoke()
            return
        }

        val notifyContent = buildString {
            if (match.code != null) append("验证码 ${match.code}")
            else append(match.reason)
            if (!phone.isNullOrBlank()) append(" · $phone")
            if (sourceName.isNotBlank()) append(" · $sourceName")
            append(" · $slotLabel")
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

        if (!prefs.apiReportEnabled) {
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
                    webhookResult = "未启用API上报"
                )
            )
            asyncFinish?.invoke()
            return
        }
        pending.set(1)

        when {
            phone.isNullOrBlank() -> finishOne("API", "失败:未知收信卡槽，请确认卡1/卡2号码已保存")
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
}
