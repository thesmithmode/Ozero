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
import kotlin.math.min
import ru.ozero.app.R
import ru.ozero.app.ui.settings.engines.UrnetworkBalanceDetails
import ru.ozero.app.ui.settings.engines.UrnetworkBalanceFrame
import ru.ozero.app.ui.theme.OzeroPalette
import ru.ozero.app.ui.utils.formatBytes
import ru.ozero.app.urnetwork.UrnetworkBalanceState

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
    UrnetworkBalanceDetails(
        usedBytes = snapshot.usedBytes,
        pendingBytes = snapshot.pendingBytes,
        availableBytes = available,
        totalBytes = total,
        usedLabel = stringResource(R.string.urnetwork_balance_used),
        pendingLabel = stringResource(R.string.urnetwork_balance_pending),
        availableLabel = stringResource(R.string.urnetwork_balance_available),
        dailyLabel = stringResource(R.string.urnetwork_daily_allocation),
        usedValue = formatBytes(snapshot.usedBytes),
        pendingValue = formatBytes(snapshot.pendingBytes),
        availableValue = formatBytes(available),
        dailyValue = formatBytes(displayStart),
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
