package com.handleapp.smsrelay

import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors

object WebhookClient {
    private val executor = Executors.newSingleThreadExecutor()

    fun postAsync(url: String, text: String, onDone: (String) -> Unit) {
        executor.execute {
            onDone(postSync(url, text))
        }
    }

    fun postSync(url: String, text: String): String {
        if (url.isBlank()) return "跳过:未配置Webhook"
        return try {
            val payload = JSONObject()
                .put("msg_type", "text")
                .put("content", JSONObject().put("text", text))
                .toString()

            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 8000
                readTimeout = 8000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            OutputStreamWriter(conn.outputStream, StandardCharsets.UTF_8).use { it.write(payload) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.use { BufferedReader(InputStreamReader(it, StandardCharsets.UTF_8)).readText() }
                ?.take(200)
                ?: ""
            conn.disconnect()
            "HTTP $code ${body.replace('\n', ' ')}"
        } catch (e: Exception) {
            "失败:${e.javaClass.simpleName}:${e.message?.take(80)}"
        }
    }

    fun buildMessage(
        simSummary: String,
        from: String,
        reason: String,
        code: String?,
        phone: String?,
        body: String
    ): String {
        val sb = StringBuilder()
        sb.appendLine("【SMS命中】$simSummary")
        sb.appendLine("发件人: $from")
        sb.appendLine("原因: $reason")
        if (!code.isNullOrBlank()) {
            sb.appendLine("验证码: $code")
        }
        if (!phone.isNullOrBlank()) {
            sb.appendLine("手机号: $phone")
        }
        sb.append("摘要: ").append(body.take(300))
        return sb.toString()
    }
}
