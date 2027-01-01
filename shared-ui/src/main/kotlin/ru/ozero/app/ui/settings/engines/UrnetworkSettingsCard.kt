package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.theme.OzeroPalette

@Composable
fun UrnetworkLoadingContent(modifier: Modifier = Modifier) {
    Column(
        modifier.fillMaxSize(),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        CircularProgressIndicator()
    }
}

@Composable
fun UrnetworkDisconnectedContent(
    balance: UrnetworkBalanceCardState,
    connectFirst: String,
    settings: UrnetworkSettingsState,
    actions: UrnetworkSettingsActions,
    modifier: Modifier = Modifier,
    banner: Pair<String, String>? = null,
) {
    Column(
        modifier = modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        banner?.let { (title, message) -> UrnetworkInsufficientBalanceBanner(title, message) }
        UrnetworkBalanceCard(balance)
        UrnetworkConnectFirstCard(connectFirst)
        UrnetworkSettingsCard(settings, actions)
    }
}

/** Android's settings card layout; platform adapters provide only supported controls. */
@Composable
fun UrnetworkSettingsCard(
    traffic: @Composable () -> Unit,
    mode: @Composable () -> Unit,
    checkIp: @Composable () -> Unit,
    provide: (@Composable () -> Unit)? = null,
) {
    UrnetworkSettingsFrame {
        provide?.invoke()
        traffic()
        UrnetworkSectionDivider()
        mode()
        UrnetworkSectionDivider()
        checkIp()
    }
}

/** Android traffic row, with optional navigation and platform-provided loading/error details. */
@Composable
fun UrnetworkSharedTrafficRow(
    title: String,
    value: @Composable () -> Unit,
    onClick: (() -> Unit)? = null,
) {
    val action = if (onClick == null) Modifier else Modifier.clickable(onClick = onClick)
    Row(
        modifier = Modifier.fillMaxWidth().then(action).padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, color = OzeroPalette.Text)
            value()
        }
        if (onClick != null) {
            Text("›", style = MaterialTheme.typography.bodyLarge, color = OzeroPalette.Text3)
        }
    }
}

data class UrnetworkProvideState(
    val title: String,
    val modeTitle: String,
    val description: String?,
    val choices: List<Pair<String, String>>,
    val selected: String,
)

data class UrnetworkSettingsState(
    val provide: UrnetworkProvideState?,
    val trafficTitle: String,
    val trafficValue: String,
    val trafficExtra: String? = null,
    val trafficSecondaryColor: Boolean = true,
    val trafficTag: String? = null,
    val modeLabels: UrnetworkModeLabels,
    val selectedMode: String,
    val fixedIp: Boolean,
    val allowDirect: Boolean,
    val modeEnabled: Boolean = true,
    val modeTagPrefix: String? = null,
    val switchTagsOnControl: Boolean = false,
    val modeError: String? = null,
    val checkIpLabel: String,
    val checkIpEnabled: Boolean = true,
    val checkIpTag: String? = null,
    val checkIpWarning: String? = null,
    val checkIpError: String? = null,
)

data class UrnetworkSettingsActions(
    val selectProvide: (String) -> Unit = {},
    val openTraffic: (() -> Unit)? = null,
    val selectMode: (String) -> Unit,
    val toggleFixedIp: (Boolean) -> Unit,
    val toggleAllowDirect: (Boolean) -> Unit,
    val checkIp: () -> Unit,
)

@Composable
fun UrnetworkSettingsCard(state: UrnetworkSettingsState, actions: UrnetworkSettingsActions) {
    UrnetworkSettingsCard(
        provide = state.provide?.let { provide ->
            {
                UrnetworkProvideNetworkSection(
                    title = provide.title, modeTitle = provide.modeTitle,
                    description = provide.description, choices = provide.choices,
                    selected = provide.selected, onSelect = actions.selectProvide,
                )
            }
        },
        traffic = {
            UrnetworkSharedTrafficRow(title = state.trafficTitle, onClick = actions.openTraffic, value = {
                Text(
                    state.trafficValue,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (state.trafficSecondaryColor) OzeroPalette.Text2 else Color.Unspecified,
                    modifier = state.trafficTag?.let { Modifier.testTag(it) } ?: Modifier,
                )
                state.trafficExtra?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            })
        },
        mode = {
            UrnetworkModeSection(
                selected = state.selectedMode, fixedIp = state.fixedIp, allowDirect = state.allowDirect,
                labels = state.modeLabels, onSelect = actions.selectMode,
                onToggleFixedIp = actions.toggleFixedIp, onToggleAllowDirect = actions.toggleAllowDirect,
                enabled = state.modeEnabled, modeTestTagPrefix = state.modeTagPrefix,
                switchTagsOnControl = state.switchTagsOnControl,
            )
            state.modeError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        },
        checkIp = {
            UrnetworkCheckIpRow(
                label = state.checkIpLabel, onClick = actions.checkIp, enabled = state.checkIpEnabled,
                modifier = state.checkIpTag?.let { Modifier.testTag(it) } ?: Modifier,
            )
            state.checkIpWarning?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            state.checkIpError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        },
    )
}

@Composable
fun UrnetworkInsufficientBalanceBanner(title: String, message: String, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier.fillMaxWidth().testTag("urnetwork_insufficient_balance_banner"),
        colors = CardDefaults.cardColors(containerColor = OzeroPalette.Bg1),
        border = BorderStroke(1.dp, OzeroPalette.StateDanger),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = OzeroPalette.StateDanger)
            Text(
                message, style = MaterialTheme.typography.bodyMedium, color = OzeroPalette.Text2,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
    }
}
