package com.handleapp.smsrelay

data class PendingReport(
    val id: String,
    val from: String,
    val cleanBody: String,
    val sourceName: String,
    val code: String,
    val reason: String,
    val simSummary: String,
    val createdAtMs: Long = System.currentTimeMillis()
)

object PendingReportStore {
    private val lock = Any()
    private val map = LinkedHashMap<String, PendingReport>()

    fun put(report: PendingReport) {
        synchronized(lock) {
            pruneLocked()
            map[report.id] = report
        }
    }

    fun take(id: String): PendingReport? {
        synchronized(lock) {
            pruneLocked()
            return map.remove(id)
        }
    }

    fun removeByCode(code: String) {
        synchronized(lock) {
            val keys = map.filter { it.value.code == code }.keys.toList()
            keys.forEach { map.remove(it) }
        }
    }

    private fun pruneLocked() {
        val now = System.currentTimeMillis()
        val it = map.entries.iterator()
        while (it.hasNext()) {
            if (now - it.next().value.createdAtMs > 10 * 60_000L) it.remove()
        }
    }
}
