package com.handleapp.smsrelay

import android.content.Context
import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

object InboxScanner {
    private const val TAG = "InboxScanner"
    private val executor = Executors.newSingleThreadExecutor()

    data class ScanResult(
        val total: Int,
        val matched: Int,
        val sample: String
    )

    fun scanRecentAsync(
        context: Context,
        limit: Int = 10,
        onDone: (ScanResult) -> Unit
    ) {
        val app = context.applicationContext
        executor.execute {
            try {
                EventStore.clearDedupe()
                val rows = SmsInboxReader.latest(app, limit)
                Log.i(TAG, "manual scan got ${rows.size} rows")
                val prefs = Prefs(app)
                val matched = AtomicInteger(0)
                if (rows.isEmpty()) {
                    onDone(ScanResult(0, 0, "收件箱读到 0 条（检查 READ_SMS）"))
                    return@execute
                }

                // Process synchronously for webhook so UI can wait a bit; still async HTTP inside.
                for (sms in rows.reversed()) {
                    val before = EventStore.list(app).size
                    val match = SmsMatcher.match(sms.body, prefs)
                    if (match.matched) {
                        matched.incrementAndGet()
                        val sim = SimInfo(null, "收件箱", "扫描")
                        // Force process: clear dedupe each item not needed if we cleared once
                        SmsProcessor.handle(
                            context = app,
                            from = sms.from,
                            body = sms.body,
                            simSummary = sim.summary(),
                            slotLabel = "收件箱"
                        )
                        // Give webhook thread a moment — events may arrive slightly later
                        Log.i(TAG, "queued hit id=${sms.id} reason=${match.reason}")
                    }
                    if (sms.id > prefs.lastSmsId) prefs.lastSmsId = sms.id
                    // silence unused
                    if (before < 0) Unit
                }

                val sample = rows.first().let { "${it.from}: ${it.body.take(40)}" }
                // Brief wait so first webhook callbacks can land
                Thread.sleep(1200)
                onDone(ScanResult(rows.size, matched.get(), sample))
            } catch (e: Exception) {
                Log.e(TAG, "scan failed", e)
                onDone(ScanResult(0, 0, "异常: ${e.message}"))
            }
        }
    }
}
