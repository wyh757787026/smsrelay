package com.handleapp.smsrelay

import android.content.Context
import android.content.Intent
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class RelayEvent(
    val timeMs: Long,
    val from: String,
    val body: String,
    val simSummary: String,
    val reason: String,
    val code: String?,
    val phone: String?,
    val sourceName: String?,
    val webhookResult: String
) {
    fun timeText(): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(timeMs))

    fun sourceLabel(): String {
        sourceName?.takeIf { it.isNotBlank() }?.let { return it }
        // 兼容旧日志：从正文 / 原因里回填
        SmsMatcher.extractSourceName(body)?.let { return it }
        Regex("信源:([^+\\s]+)").find(reason)?.groupValues?.getOrNull(1)?.let { return it }
        Regex("或:([^+\\s]+)").find(reason)?.groupValues?.getOrNull(1)?.let { return it }
        return "未知信源"
    }

    fun codeLabel(): String = code?.takeIf { it.isNotBlank() } ?: "—"

    fun statusLabel(): String = webhookResult.ifBlank { "未知" }
}

object EventStore {
    const val ACTION_EVENTS_UPDATED = "com.handleapp.smsrelay.EVENTS_UPDATED"
    private const val PREFS = "sms_relay_events"
    private const val KEY = "events_json"
    private const val MAX = 50

    private val dedupeLock = Any()
    private val recentKeys = LinkedHashMap<String, Long>()
    private val recentBodies = LinkedHashMap<String, String>()

    fun shouldSkipDuplicate(
        phone: String?,
        code: String?,
        body: String,
        windowMs: Long = 120_000L
    ): Boolean {
        synchronized(dedupeLock) {
            val now = System.currentTimeMillis()
            val iterator = recentKeys.entries.iterator()
            while (iterator.hasNext()) {
                val e = iterator.next()
                if (now - e.value > windowMs) {
                    iterator.remove()
                    recentBodies.remove(e.key)
                }
            }
            val key = when {
                !phone.isNullOrBlank() && !code.isNullOrBlank() -> "pc:$phone|$code"
                !code.isNullOrBlank() -> "c:$code|${body.take(40)}"
                else -> "b:${body.take(80)}"
            }
            val prevBody = recentBodies[key]
            if (recentKeys.containsKey(key)) {
                // 通知截断文案先到后，收件箱完整短信允许补报一次
                if (prevBody != null && isBetterBody(body, prevBody)) {
                    recentBodies[key] = body
                    recentKeys[key] = now
                    return false
                }
                return true
            }
            recentKeys[key] = now
            recentBodies[key] = body
            return false
        }
    }

    private fun isBetterBody(newBody: String, oldBody: String): Boolean {
        val newer = SmsMatcher.normalizeSmsBody(newBody)
        val older = SmsMatcher.normalizeSmsBody(oldBody)
        if (newer.isBlank()) return false
        if (SmsMatcher.looksTruncatedNotifyText(older) &&
            !SmsMatcher.looksTruncatedNotifyText(newer)
        ) {
            return true
        }
        return newer.length >= older.length + 12
    }

    fun clearDedupe() {
        synchronized(dedupeLock) {
            recentKeys.clear()
            recentBodies.clear()
        }
    }

    fun add(context: Context, event: RelayEvent) {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val arr = try {
            JSONArray(sp.getString(KEY, "[]"))
        } catch (_: Exception) {
            JSONArray()
        }
        val obj = JSONObject()
            .put("timeMs", event.timeMs)
            .put("from", event.from)
            .put("body", event.body)
            .put("simSummary", event.simSummary)
            .put("reason", event.reason)
            .put("code", event.code ?: "")
            .put("phone", event.phone ?: "")
            .put("sourceName", event.sourceName ?: "")
            .put("webhookResult", event.webhookResult)
        val next = JSONArray()
        next.put(obj)
        val limit = minOf(arr.length(), MAX - 1)
        for (i in 0 until limit) {
            next.put(arr.getJSONObject(i))
        }
        sp.edit().putString(KEY, next.toString()).apply()
        context.sendBroadcast(Intent(ACTION_EVENTS_UPDATED).setPackage(context.packageName))
    }

    fun latest(context: Context): RelayEvent? = list(context).firstOrNull()

    fun list(context: Context): List<RelayEvent> {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val arr = try {
            JSONArray(sp.getString(KEY, "[]"))
        } catch (_: Exception) {
            return emptyList()
        }
        val out = ArrayList<RelayEvent>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            out.add(
                RelayEvent(
                    timeMs = o.optLong("timeMs"),
                    from = o.optString("from"),
                    body = o.optString("body"),
                    simSummary = o.optString("simSummary"),
                    reason = o.optString("reason"),
                    code = o.optString("code").ifBlank { null },
                    phone = o.optString("phone").ifBlank { null },
                    sourceName = o.optString("sourceName").ifBlank { null },
                    webhookResult = o.optString("webhookResult")
                )
            )
        }
        return out
    }

    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY).apply()
        context.sendBroadcast(Intent(ACTION_EVENTS_UPDATED).setPackage(context.packageName))
    }
}
