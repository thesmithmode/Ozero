package ru.ozero.app.ui.urnetwork

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import kotlin.math.min
import ru.ozero.app.R
import ru.ozero.app.ui.settings.engines.UrnetworkBalanceCardState
import ru.ozero.app.ui.settings.engines.UrnetworkBalanceDetailsState
import ru.ozero.app.ui.utils.formatBytes
import ru.ozero.app.urnetwork.UrnetworkBalanceState

@Composable
fun UrnetworkBalanceCard(state: UrnetworkBalanceState, modifier: Modifier = Modifier) {
    ru.ozero.app.ui.settings.engines.UrnetworkBalanceCard(urnetworkBalanceCardState(state), modifier)
}

@Composable
internal fun urnetworkBalanceCardState(state: UrnetworkBalanceState): UrnetworkBalanceCardState {
    val snapshot = state.snapshot
    val details = if (snapshot == null || state.lastError != null) {
        null
    } else {
        val available = state.availableBytes
        UrnetworkBalanceDetailsState(
            usedBytes = snapshot.usedBytes, pendingBytes = snapshot.pendingBytes, availableBytes = available,
            totalBytes = snapshot.usedBytes + snapshot.pendingBytes + available,
            usedLabel = stringResource(R.string.urnetwork_balance_used),
            pendingLabel = stringResource(R.string.urnetwork_balance_pending),
            availableLabel = stringResource(R.string.urnetwork_balance_available),
            dailyLabel = stringResource(R.string.urnetwork_daily_allocation),
            usedValue = formatBytes(snapshot.usedBytes), pendingValue = formatBytes(snapshot.pendingBytes),
            availableValue = formatBytes(available),
            dailyValue = formatBytes(snapshot.startBalanceBytes.coerceAtLeast(0L)),
        )
    }
    val stats = mutableListOf<Pair<String, String>>()
    if (details != null && state.meanReliabilityWeight > 0.0) {
        stats += stringResource(R.string.urnetwork_reliability_label, state.meanReliabilityWeight * 100.0) to
            stringResource(R.string.urnetwork_reliability_bonus, min(state.meanReliabilityWeight * 100.0, 100.0))
    }
    if (details != null && state.totalReferrals > 0L) {
        stats += stringResource(R.string.urnetwork_referrals_label, state.totalReferrals) to
            stringResource(R.string.urnetwork_referral_bonus, state.totalReferrals * 30L)
    }
    val message = when {
        state.lastError != null -> stringResource(R.string.urnetwork_balance_error, state.lastError)
        snapshot == null -> stringResource(R.string.urnetwork_balance_empty)
        else -> null
    }
    return UrnetworkBalanceCardState(stringResource(R.string.urnetwork_balance_title), details, message, stats = stats)
}
