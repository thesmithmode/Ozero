package ru.ozero.app.ui.urnetwork

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import ru.ozero.app.R
import ru.ozero.app.ui.theme.OzeroPalette
import ru.ozero.app.ui.settings.engines.UrnetworkBalanceFrame
import ru.ozero.app.ui.settings.engines.UrnetworkBalanceRow
import ru.ozero.app.ui.settings.engines.UrnetworkTrafficProgressBar
import ru.ozero.app.ui.utils.formatBytes
import ru.ozero.app.urnetwork.UrnetworkBalanceState
import kotlin.math.min

@Composable
fun UrnetworkBalanceCard(
    state: UrnetworkBalanceState,
    modifier: Modifier = Modifier,
) {
    UrnetworkBalanceFrame(title = stringResource(R.string.urnetwork_balance_title), modifier = modifier) {
        val snapshot = state.snapshot
        when {
            state.lastError != null -> Text(
                text = stringResource(R.string.urnetwork_balance_error, state.lastError),
                style = MaterialTheme.typography.bodySmall,
                color = OzeroPalette.Text2,
            )
            snapshot == null -> Text(
                text = stringResource(R.string.urnetwork_balance_empty),
                style = MaterialTheme.typography.bodySmall,
                color = OzeroPalette.Text2,
            )
            else -> BalanceDetails(state = state)
        }
    }
}

@Composable
private fun BalanceDetails(state: UrnetworkBalanceState) {
    val snapshot = state.snapshot ?: return
    val displayStart = snapshot.startBalanceBytes.coerceAtLeast(0L)
    val available = state.availableBytes
    val total = snapshot.usedBytes + snapshot.pendingBytes + available
    TrafficProgressBar(
        usedBytes = snapshot.usedBytes,
        pendingBytes = snapshot.pendingBytes,
        availableBytes = available,
        totalBytes = total,
    )
    UrnetworkBalanceRow(
        label = stringResource(R.string.urnetwork_balance_available),
        value = formatBytes(available),
        highlight = true,
    )
    UrnetworkBalanceRow(
        label = stringResource(R.string.urnetwork_balance_used),
        value = formatBytes(snapshot.usedBytes),
    )
    if (snapshot.pendingBytes > 0L) {
        UrnetworkBalanceRow(
            label = stringResource(R.string.urnetwork_balance_pending),
            value = formatBytes(snapshot.pendingBytes),
        )
    }
    UrnetworkBalanceRow(
        label = stringResource(R.string.urnetwork_daily_allocation),
        value = formatBytes(displayStart),
    )
    if (state.meanReliabilityWeight > 0.0 || state.totalReferrals > 0L) {
        HorizontalDivider(color = OzeroPalette.Line)
        if (state.meanReliabilityWeight > 0.0) {
            val bonusGib = min(state.meanReliabilityWeight * 100.0, 100.0)
            StatRow(
                label = stringResource(
                    R.string.urnetwork_reliability_label,
                    state.meanReliabilityWeight * 100.0,
                ),
                value = stringResource(R.string.urnetwork_reliability_bonus, bonusGib),
            )
        }
        if (state.totalReferrals > 0L) {
            StatRow(
                label = stringResource(R.string.urnetwork_referrals_label, state.totalReferrals),
                value = stringResource(R.string.urnetwork_referral_bonus, state.totalReferrals * 30L),
            )
        }
    }
}

@Composable
private fun TrafficProgressBar(
    usedBytes: Long,
    pendingBytes: Long,
    availableBytes: Long,
    totalBytes: Long,
) {
    UrnetworkTrafficProgressBar(
        usedBytes = usedBytes,
        pendingBytes = pendingBytes,
        availableBytes = availableBytes,
        totalBytes = totalBytes,
        usedLabel = stringResource(R.string.urnetwork_balance_used),
        pendingLabel = stringResource(R.string.urnetwork_balance_pending),
        availableLabel = stringResource(R.string.urnetwork_balance_available),
    )
}

@Composable
private fun StatRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = OzeroPalette.Text2,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            color = OzeroPalette.Text2,
        )
    }
}
