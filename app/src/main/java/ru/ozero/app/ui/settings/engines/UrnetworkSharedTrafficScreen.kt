package ru.ozero.app.ui.settings.engines

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ru.ozero.app.R
import ru.ozero.app.ui.utils.formatBytes
import ru.ozero.app.urnetwork.DayBytes

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UrnetworkSharedTrafficScreen(
    onBack: () -> Unit,
    viewModel: UrnetworkSharedTrafficViewModel = hiltViewModel(),
) {
    val unpaidBytes by viewModel.unpaidBytes.collectAsStateWithLifecycle()
    val isLoading by viewModel.isLoading.collectAsStateWithLifecycle()
    val dailyBytes by viewModel.dailyBytes.collectAsStateWithLifecycle()
    UrnetworkSharedTrafficContent(
        state = UrnetworkSharedTrafficUiState(
            unpaidBytes = unpaidBytes,
            isLoading = isLoading,
            dailyBytes = dailyBytes,
        ),
        onBack = onBack,
    )
}

internal data class UrnetworkSharedTrafficUiState(
    val unpaidBytes: Long,
    val isLoading: Boolean,
    val dailyBytes: List<DayBytes>,
)

@Composable
internal fun UrnetworkSharedTrafficContent(state: UrnetworkSharedTrafficUiState, onBack: () -> Unit) {
    val peakFormat = stringResource(R.string.urnetwork_shared_traffic_chart_peak, "%s")
    UrnetworkSharedTrafficRenderer(
        state = SharedTrafficState(
            state.unpaidBytes, state.isLoading, state.dailyBytes.map { SharedTrafficDay(it.date, it.bytes) },
        ),
        labels = SharedTrafficLabels(
            title = stringResource(R.string.urnetwork_shared_traffic_title),
            back = stringResource(R.string.settings_back),
            chartTitle = stringResource(R.string.urnetwork_shared_traffic_chart_title),
            chartEmpty = stringResource(R.string.urnetwork_shared_traffic_chart_empty),
            provided = stringResource(R.string.urnetwork_shared_traffic_provided),
            formatBytes = ::formatBytes,
            peak = { peakFormat.replace("%s", it) },
        ),
        onBack = onBack,
    )
}

object UrnetworkSharedTrafficTestTags {
    const val LOADING = SharedTrafficTags.LOADING
    const val LOADING_INDICATOR = SharedTrafficTags.LOADING_INDICATOR
    const val CONTENT = SharedTrafficTags.CONTENT
}
