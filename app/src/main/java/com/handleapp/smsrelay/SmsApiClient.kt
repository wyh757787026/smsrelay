package com.handleapp.smsrelay

import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors

/**
 * 桌面短信中转 API（上报 submit 免登录）
 * POST {baseUrl}/sitegen-chat/api/desktop/sms/submit
 *
 * phone / codeText(验证码数字) / sourceName(关键词) / remark(完整短信)
 */
object SmsApiClient {
    private val executor = Executors.newSingleThreadExecutor()

    const val DEFAULT_BASE_URL = "https://keminon.cn/prod-api/"

    data class SubmitResult(
        val ok: Boolean,
        val summary: String,
        val matched: Boolean? = null,
        val discarded: Boolean? = null,
        val raw: String = ""
    )

    fun submitAsync(
        baseUrl: String,
        phone: String,
        codeText: String,
        sourceName: String,
        remark: String,
        onDone: (SubmitResult) -> Unit
    ) {
        executor.execute {
            onDone(submitSync(baseUrl, phone, codeText, sourceName, remark))
        }
    }

    fun submitSync(
        baseUrl: String,
        phone: String,
        codeText: String,
        sourceName: String,
        remark: String
    ): SubmitResult {
        val p = phone.trim()
        val code = codeText.trim()
        val source = sourceName.trim().take(64)
        val full = remark.trim()
        if (p.isEmpty()) return SubmitResult(false, "跳过:手机号为空")
        if (p.length > 32) return SubmitResult(false, "跳过:手机号超过32位")
        if (code.isEmpty()) return SubmitResult(false, "跳过:验证码为空")
        if (full.isEmpty()) return SubmitResult(false, "跳过:短信原文为空")

        val url = joinUrl(baseUrl, "sitegen-chat/api/desktop/sms/submit")
        return try {
            val payload = JSONObject()
                .put("phone", p)
                .put("codeText", code)
                .put("sourceName", source)
                .put("remark", full)
                .toString()

            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 10000
                readTimeout = 10000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            OutputStreamWriter(conn.outputStream, StandardCharsets.UTF_8).use { it.write(payload) }
            val http = conn.responseCode
            val stream = if (http in 200..299) conn.inputStream else conn.errorStream
            val raw = stream?.use {
                BufferedReader(InputStreamReader(it, StandardCharsets.UTF_8)).readText()
            }.orEmpty()
            conn.disconnect()

            if (http !in 200..299) {
                return SubmitResult(false, "HTTP $http ${raw.take(120)}", raw = raw)
            }

            val json = try {
                JSONObject(raw)
            } catch (_: Exception) {
                return SubmitResult(false, "响应非JSON:${raw.take(80)}", raw = raw)
            }

            val biz = json.optInt("code", -1)
            val msg = json.optString("msg", "")
            if (biz != 200) {
                return SubmitResult(false, "业务$biz:$msg", raw = raw)
            }

            val data = json.optJSONObject("data")
            val matched = if (data?.has("matched") == true) data.optBoolean("matched") else null
            val discarded = if (data?.has("discarded") == true) data.optBoolean("discarded") else null
            val status = data?.optString("status").orEmpty()
            val id = data?.optString("id").orEmpty()
            val summary = when {
                discarded == true -> "上报成功(未匹配已丢弃)"
                matched == true -> "上报成功(命中预约 id=$id)"
                matched == false -> "上报成功(未命中预约已入库 id=$id)"
                else -> "上报成功${if (id.isNotBlank()) " id=$id" else ""} ${status.ifBlank { msg }}"
            }
            SubmitResult(
                ok = true,
                summary = summary,
                matched = matched,
                discarded = discarded,
                raw = raw
            )
        } catch (e: Exception) {
            SubmitResult(false, "失败:${e.javaClass.simpleName}:${e.message?.take(80)}")
        }
    }

    fun joinUrl(baseUrl: String, path: String): String {
        val base = baseUrl.trim().ifBlank { DEFAULT_BASE_URL }
        val b = if (base.endsWith("/")) base else "$base/"
        val p = path.trimStart('/')
        return b + p
    }
}
