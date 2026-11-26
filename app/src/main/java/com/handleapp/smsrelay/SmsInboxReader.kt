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
            Telephony.Sms.Inbox.CONTENT_URI,
            Telephony.Sms.CONTENT_URI,
            Uri.parse("content://sms/inbox"),
            Uri.parse("content://sms")
        )
        for (uri in uris) {
            val rows = query(context, uri, limit)
            Log.i(TAG, "uri=$uri rows=${rows.size}")
            if (rows.isNotEmpty()) return rows
        }
        return emptyList()
    }

    fun newerThan(context: Context, afterId: Long, limit: Int = 30): List<InboxSms> {
        return latest(context, limit).filter { it.id > afterId }.sortedBy { it.id }
    }

    /** 用验证码（优先）或正文片段，从最近收件箱找回完整短信 */
    fun findFullBody(
        context: Context,
        code: String?,
        hint: String,
        limit: Int = 30
    ): String? {
        val codeVal = code?.takeIf { it.isNotBlank() }
        // 先按验证码精确查，避免只扫到旧的几条截断无关短信
        if (codeVal != null) {
            val byCode = queryContaining(context, codeVal, limit)
            val best = byCode.maxByOrNull { it.body.length }
            if (best != null && !SmsMatcher.looksTruncatedNotifyText(best.body)) {
                return best.body
            }
            if (best != null) return best.body
        }

        val rows = latest(context, limit)
        if (rows.isEmpty()) return null
        val codeHit = codeVal?.let { c ->
            rows.filter { it.body.contains(c) }.maxByOrNull { it.body.length }
        }
        if (codeHit != null) return codeHit.body

        val needle = hint.filter { !it.isWhitespace() }.takeLast(24)
        if (needle.length < 8) return null
        return rows.filter { sms ->
            val body = sms.body.filter { !it.isWhitespace() }
            body.contains(needle) || needle.contains(body.takeLast(24))
        }.maxByOrNull { it.body.length }?.body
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
            val rows = try {
                context.contentResolver.query(
                    uri,
                    arrayOf(
                        Telephony.Sms._ID,
                        Telephony.Sms.ADDRESS,
                        Telephony.Sms.BODY,
                        Telephony.Sms.DATE
                    ),
                    "${Telephony.Sms.BODY} LIKE ?",
                    arrayOf("%$keyword%"),
                    "${Telephony.Sms.DATE} DESC"
                )?.use { cursor ->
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
            } catch (e: Exception) {
                Log.w(TAG, "queryContaining fail uri=$uri: ${e.message}")
                emptyList()
            }
            if (rows.isNotEmpty()) return rows
        }
        return emptyList()
    }

    private fun query(context: Context, uri: Uri, limit: Int): List<InboxSms> {
        val projection = arrayOf(
            Telephony.Sms._ID,
            Telephony.Sms.ADDRESS,
            Telephony.Sms.BODY,
            Telephony.Sms.DATE
        )
        return try {
            context.contentResolver.query(
                uri,
                projection,
                null,
                null,
                "${Telephony.Sms.DATE} DESC"
            )?.use { cursor ->
                Log.i(TAG, "cursor count=${cursor.count} cols=${cursor.columnNames.joinToString()}")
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
        } catch (e: SecurityException) {
            Log.e(TAG, "denied uri=$uri", e)
            emptyList()
        } catch (e: Exception) {
            Log.e(TAG, "fail uri=$uri msg=${e.message}", e)
            emptyList()
        }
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
        return InboxSms(id, from, body, date, null)
    }
}
