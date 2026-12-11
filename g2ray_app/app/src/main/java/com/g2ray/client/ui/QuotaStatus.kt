package com.g2ray.client.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.g2ray.client.data.quotaMonthRefreshDelayMs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

@Composable
internal fun QuotaStatus(vm: G2RayViewModel, accountId: String) {
    val owner = LocalLifecycleOwner.current
    var label by remember(accountId) { mutableStateOf("Usage: no estimate; update Usage in Settings") }
    var warning by remember(accountId) { mutableStateOf(false) }
    LaunchedEffect(accountId, owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            vm.quotaEstimates.changes.collectLatest {
                val data = withContext(Dispatchers.IO) {
                    runCatching { vm.quotaEstimates.snapshot(accountId) }.getOrNull()
                }
                val estimate = data?.estimate
                while (isActive) {
                    val now = System.currentTimeMillis()
                    val blocked = data?.isBlockedAt(now) == true
                    val remaining = estimate?.let { snapshot ->
                        snapshot.projectedUsedSeconds(now)?.let { snapshot.budgetSeconds - it }
                    }
                    warning = blocked || (remaining != null && remaining <= 3600)
                    label = when {
                        blocked -> "GitHub reported a quota/billing block this month. Try another saved Codespace or check billing."
                        estimate != null -> estimate.label(now)
                        data == null -> "Usage estimate unavailable"
                        else -> "Usage: no estimate; update Usage in Settings"
                    }
                    val untilMonth = quotaMonthRefreshDelayMs(now)
                    delay(if (!blocked && estimate?.assumedRunning == true && remaining != null && remaining > 0) {
                        minOf(untilMonth, 60_000L)
                    } else untilMonth)
                }
            }
        }
    }
    Column {
        Text(label, style = MaterialTheme.typography.bodySmall,
            color = if (warning) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
