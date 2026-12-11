package com.g2ray.client.data

import com.g2ray.client.model.G2RayAccount
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal data class QuotaEstimate(
    val usedSeconds: Long,
    val budgetSeconds: Long,
    val sampledAtMs: Long,
    val cycle: String,
    val assumedRunning: Boolean
) {
    fun projectedUsedSeconds(nowMs: Long): Long? {
        if (cycle != quotaCycle(nowMs) || nowMs < sampledAtMs) return null
        return usedSeconds + if (assumedRunning) (nowMs - sampledAtMs) / 1000 else 0
    }
    fun label(nowMs: Long): String {
        val used = projectedUsedSeconds(nowMs) ?: return "Usage estimate expired; update from panel"
        val remaining = (budgetSeconds - used).coerceAtLeast(0)
        return "Estimated remaining: ${remaining / 3600}h ${(remaining % 3600) / 60}m" +
            if (assumedRunning) " if host kept running" else " at last update"
    }
}

internal fun quotaCycle(nowMs: Long): String = SimpleDateFormat("yyyy-MM", Locale.US).apply {
    timeZone = TimeZone.getTimeZone("UTC")
}.format(Date(nowMs))

internal fun quotaMonthRefreshDelayMs(nowMs: Long): Long {
    val next = Calendar.getInstance(TimeZone.getTimeZone("UTC"), Locale.US).apply {
        timeInMillis = nowMs
        set(Calendar.DAY_OF_MONTH, 1)
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
        add(Calendar.MONTH, 1)
    }
    return (next.timeInMillis - nowMs).coerceAtLeast(1L)
}

internal data class QuotaSnapshot(val estimate: QuotaEstimate?, val blockedCycle: String?) {
    fun isBlockedAt(nowMs: Long): Boolean = blockedCycle == quotaCycle(nowMs)
}

internal class QuotaEstimateStore(private val store: SecureKeyValueStore) {
    private val _changes = MutableStateFlow(0L)
    val changes = _changes.asStateFlow()

    fun read(accountId: String): QuotaEstimate? = store.getString(key(accountId), null)?.let { text ->
        runCatching { fromJson(JSONObject(text)) }.getOrNull()
    }

    fun save(accountId: String, estimate: QuotaEstimate) {
        validate(estimate)
        store.putString(key(accountId), JSONObject().apply {
            put("used_seconds", estimate.usedSeconds)
            put("budget_seconds", estimate.budgetSeconds)
            put("sampled_at_ms", estimate.sampledAtMs)
            put("cycle", estimate.cycle)
            put("assumed_running", estimate.assumedRunning)
        }.toString())
        _changes.update { it + 1 }
    }

    fun recordConfirmedBlock(accountId: String, nowMs: Long = System.currentTimeMillis()) {
        store.putString("${key(accountId)}_blocked", quotaCycle(nowMs))
        _changes.update { it + 1 }
    }
    fun clearConfirmedBlock(accountId: String) {
        store.putString("${key(accountId)}_blocked", "")
        _changes.update { it + 1 }
    }
    fun isConfirmedBlocked(accountId: String, nowMs: Long = System.currentTimeMillis()): Boolean =
        store.getString("${key(accountId)}_blocked", null) == quotaCycle(nowMs)

    fun snapshot(accountId: String) = QuotaSnapshot(read(accountId), store.getString("${key(accountId)}_blocked", null))

    fun orderAccounts(accounts: List<G2RayAccount>, nowMs: Long): List<G2RayAccount> {
        val cycle = quotaCycle(nowMs)
        val blocked = accounts.filter { store.getString("${key(it.id)}_blocked", null) == cycle }.mapTo(hashSetOf()) { it.id }
        return accounts.sortedWith(compareBy<G2RayAccount> { it.id in blocked }.thenBy { it.priority })
    }

    private fun key(id: String): String { require(id.isNotBlank() && id.length <= 200); return "quota_estimate_$id" }

    companion object {
        fun fromJson(json: JSONObject): QuotaEstimate = QuotaEstimate(
            json.getLong("used_seconds"), json.getLong("budget_seconds"), json.getLong("sampled_at_ms"),
            json.getString("cycle"), json.optBoolean("assumed_running", false)
        ).also(::validate)
        private fun validate(value: QuotaEstimate) {
            require(value.usedSeconds in 0..31L * 24 * 3600 && value.budgetSeconds in 1..31L * 24 * 3600 &&
                value.sampledAtMs > 0 && value.cycle == quotaCycle(value.sampledAtMs)) { "Invalid quota estimate" }
        }
    }
}
