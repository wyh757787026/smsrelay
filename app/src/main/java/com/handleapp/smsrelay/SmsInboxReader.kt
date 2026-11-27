package com.handleapp.smsrelay

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.provider.Telephony
import android.util.Log
import androidx.core.content.ContextCompat

data class InboxSms(
    val id: Long,
    val from: String,
    val body: String,
    val dateMs: Long,
    val subId: Int?
)

object SmsInboxReader {
    private const val TAG = "SmsInboxReader"

    fun latest(context: Context, limit: Int = 20): List<InboxSms> {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) ==
            PackageManager.PERMISSION_GRANTED
        Log.i(TAG, "READ_SMS granted=$granted")

        val uris = listOf(
            Telephony.Sms.CONTENT_URI,
            Telephony.Sms.Inbox.CONTENT_URI,
            Uri.parse("content://sms"),
            Uri.parse("content://sms/inbox")
        )
        // 合并多 URI，按 id 去重，避免 inbox 先返回旧的 4 条就短路
        val merged = LinkedHashMap<Long, InboxSms>()
        for (uri in uris) {
            val rows = query(context, uri, limit)
            Log.i(TAG, "uri=$uri rows=${rows.size}")
            for (row in rows) merged[row.id] = row
        }
        // 再试按时间窗 / 未读（小米第三方有时 inbox 全量被裁，条件查询反而能出新短信）
        val since = System.currentTimeMillis() - 6L * 60L * 60L * 1000L
        for (extra in listOf(
            queryWithSelection(
                context, Telephony.Sms.CONTENT_URI,
                "${Telephony.Sms.DATE}>?", arrayOf(since.toString()), limit
            ),
            queryWithSelection(
                context, Telephony.Sms.CONTENT_URI,
                "${Telephony.Sms.READ}=?", arrayOf("0"), limit
            )
        )) {
            for (row in extra) merged[row.id] = row
        }
        return merged.values.sortedByDescending { it.dateMs }.take(limit)
    }

    fun dumpVisible(context: Context) {
        val rows = latest(context, 40)
        Log.i(
            TAG,
            "visible=${rows.size} " +
                rows.joinToString { "#{${it.id}/sub=${it.subId}/${it.from}/${it.body.take(16)}}" }
        )
    }

    fun newerThan(context: Context, afterId: Long, limit: Int = 30): List<InboxSms> {
        val fromList = latest(context, limit).filter { it.id > afterId }
        val fromProbe = probeIdsAbove(context, afterId, span = 2500)
        val merged = LinkedHashMap<Long, InboxSms>()
        for (sms in fromList + fromProbe) merged[sms.id] = sms
        return merged.values.sortedBy { it.id }.takeLast(limit)
    }

    /** 尝试读取 list 查询看不到的新短信（小米对部分验证码短号会隐藏） */
    fun probeIdsAbove(context: Context, afterId: Long, span: Int = 2500): List<InboxSms> {
        if (afterId < 0) return emptyList()
        val selected = queryWithSelection(
            context,
            Telephony.Sms.CONTENT_URI,
            "${Telephony.Sms._ID}>?",
            arrayOf(afterId.toString()),
            span.coerceAtMost(50)
        )
        if (selected.isNotEmpty()) {
            Log.i(TAG, "probe selection _id>$afterId hit=${selected.size}")
        }
        return selected
    }

    /** 用验证码（优先）或正文片段，从最近收件箱找回完整短信 */
    fun findFullBody(
        context: Context,
        code: String?,
        hint: String,
        limit: Int = 30
    ): String? = findFullSms(context, code, hint, limit)?.body

    fun findFullSms(
        context: Context,
        code: String?,
        hint: String,
        limit: Int = 30
    ): InboxSms? {
        val codeVal = code?.takeIf { it.isNotBlank() }
        if (codeVal != null) {
            val byCode = queryContaining(context, codeVal, limit)
            val best = byCode.maxByOrNull { sms ->
                (if (sms.subId != null && sms.subId >= 0) 1_000_000 else 0) + sms.body.length
            }
            if (best != null && !SmsMatcher.looksTruncatedNotifyText(best.body)) {
                return best
            }
            if (best != null) return best
        }

        val rows = latest(context, limit)
        val maxVisibleId = rows.maxOfOrNull { it.id } ?: 0L
        // list 被裁时，按 id 探测新短信再匹配验证码
        val probed = if (maxVisibleId > 0) probeIdsAbove(context, maxVisibleId, span = 2500) else emptyList()
        val all = (rows + probed).distinctBy { it.id }

        if (codeVal != null) {
            val codeHit = all.filter { it.body.contains(codeVal) }.maxByOrNull { sms ->
                (if (sms.subId != null && sms.subId >= 0) 1_000_000 else 0) + sms.body.length
            }
            if (codeHit != null) return codeHit
        }
        if (all.isEmpty()) return null

        val needle = hint.filter { !it.isWhitespace() }.takeLast(24)
        if (needle.length < 8) return null
        return all.filter { sms ->
            val body = sms.body.filter { !it.isWhitespace() }
            body.contains(needle) || needle.contains(body.takeLast(24))
        }.maxByOrNull { it.body.length }
    }

    fun findByUri(context: Context, uri: Uri): InboxSms? {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) return null
        return try {
            context.contentResolver.query(uri, smsProjection(), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) parse(cursor) else null
            }
        } catch (e: Exception) {
            Log.w(TAG, "findByUri fail $uri: ${e.message}")
            // 尝试用末段 id
            val id = uri.lastPathSegment?.toLongOrNull() ?: return null
            findById(context, id)
        }
    }

    fun findById(context: Context, id: Long): InboxSms? {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) return null
        // 小米：带 id 的直接 URI 往往比 WHERE _id=? 更能穿过私信白名单过滤
        val directUris = listOf(
            Uri.parse("content://sms/inbox/$id"),
            Uri.parse("content://sms/$id"),
            android.content.ContentUris.withAppendedId(Telephony.Sms.Inbox.CONTENT_URI, id),
            android.content.ContentUris.withAppendedId(Telephony.Sms.CONTENT_URI, id)
        )
        for (uri in directUris) {
            try {
                context.contentResolver.query(uri, smsProjection(), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val sms = parse(cursor)
                        if (sms != null) {
                            Log.i(TAG, "findById ok id=$id subId=${sms.subId} via=$uri")
                            return sms
                        }
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "findById direct fail id=$id uri=$uri: ${e.message}")
            }
        }
        val bases = listOf(
            Telephony.Sms.CONTENT_URI,
            Telephony.Sms.Inbox.CONTENT_URI,
            Uri.parse("content://sms")
        )
        for (base in bases) {
            try {
                context.contentResolver.query(
                    base,
                    smsProjection(),
                    "${Telephony.Sms._ID}=?",
                    arrayOf(id.toString()),
                    null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) return parse(cursor)
                }
            } catch (e: Exception) {
                Log.d(TAG, "findById where fail id=$id: ${e.message}")
            }
        }
        return null
    }

    private fun queryContaining(context: Context, keyword: String, limit: Int): List<InboxSms> {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) return emptyList()
        val uris = listOf(
            Telephony.Sms.Inbox.CONTENT_URI,
            Telephony.Sms.CONTENT_URI,
            Uri.parse("content://sms/inbox")
        )
        for (uri in uris) {
            val rows = queryWithSelection(
                context,
                uri,
                "${Telephony.Sms.BODY} LIKE ?",
                arrayOf("%$keyword%"),
                limit
            )
            if (rows.isNotEmpty()) return rows
        }
        return emptyList()
    }

    private fun queryWithSelection(
        context: Context,
        uri: Uri,
        selection: String?,
        args: Array<String>?,
        limit: Int
    ): List<InboxSms> {
        val projections = listOf(
            smsProjection(),
            arrayOf(
                Telephony.Sms._ID,
                Telephony.Sms.ADDRESS,
                Telephony.Sms.BODY,
                Telephony.Sms.DATE,
                "sub_id"
            ),
            arrayOf(
                Telephony.Sms._ID,
                Telephony.Sms.ADDRESS,
                Telephony.Sms.BODY,
                Telephony.Sms.DATE
            )
        )
        for (proj in projections) {
            try {
                val rows = context.contentResolver.query(
                    uri,
                    proj,
                    selection,
                    args,
                    "${Telephony.Sms.DATE} DESC"
                )?.use { cursor ->
                    Log.i(
                        TAG,
                        "query uri=$uri cols=${cursor.columnNames.joinToString()} count=${cursor.count}"
                    )
                    val out = ArrayList<InboxSms>(limit)
                    var n = 0
                    while (cursor.moveToNext() && n < limit) {
                        parse(cursor)?.let {
                            out.add(it)
                            n++
                        }
                    }
                    out
                } ?: emptyList()
                if (rows.isNotEmpty()) return rows
            } catch (e: Exception) {
                Log.w(TAG, "query fail uri=$uri proj=${proj.joinToString()}: ${e.message}")
            }
        }
        return emptyList()
    }

    private fun smsProjection(): Array<String> = arrayOf(
        Telephony.Sms._ID,
        Telephony.Sms.ADDRESS,
        Telephony.Sms.BODY,
        Telephony.Sms.DATE,
        // SUBSCRIPTION_ID 常量值就是 "sub_id"，勿重复列名，否则部分机型查询会失败并丢掉卡槽
        Telephony.Sms.SUBSCRIPTION_ID
    )

    private fun query(context: Context, uri: Uri, limit: Int): List<InboxSms> {
        return try {
            queryWithSelection(context, uri, null, null, limit)
        } catch (e: SecurityException) {
            Log.e(TAG, "denied uri=$uri", e)
            emptyList()
        }
    }

    private fun readSubId(cursor: Cursor): Int? {
        val names = listOf(
            Telephony.Sms.SUBSCRIPTION_ID,
            "sub_id",
            "sim_id",
            "phone_id"
        )
        for (name in names) {
            val idx = cursor.getColumnIndex(name)
            if (idx < 0 || cursor.isNull(idx)) continue
            val v = cursor.getInt(idx)
            if (v >= 0) return v
        }
        return null
    }

    private fun parse(cursor: Cursor): InboxSms? {
        val idIdx = cursor.getColumnIndex(Telephony.Sms._ID)
        val addrIdx = cursor.getColumnIndex(Telephony.Sms.ADDRESS)
        val bodyIdx = cursor.getColumnIndex(Telephony.Sms.BODY)
        val dateIdx = cursor.getColumnIndex(Telephony.Sms.DATE)
        if (idIdx < 0 || bodyIdx < 0) return null
        val id = cursor.getLong(idIdx)
        val from = if (addrIdx >= 0) cursor.getString(addrIdx) ?: "未知" else "未知"
        val body = cursor.getString(bodyIdx) ?: return null
        val date = if (dateIdx >= 0) cursor.getLong(dateIdx) else System.currentTimeMillis()
        val subId = readSubId(cursor)
        return InboxSms(id, from, body, date, subId)
    }
}
