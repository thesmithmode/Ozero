package ru.ozero.shared.routing

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroupAction

/** Controls shared by both platforms for traffic outside the ordered groups. */
@Composable
fun RoutingPolicyDefaults(
    config: RoutingConfig,
    engines: List<String>,
    directAllowed: Boolean,
    actionLabel: (RoutingGroupAction) -> String,
    privateLabel: String,
    onFinalAction: (RoutingGroupAction) -> Unit,
    onDnsProvider: (DnsProvider) -> Unit,
    onPrivateDirect: (Boolean) -> Unit,
    enabled: Boolean = true,
    actionModifier: (RoutingGroupAction) -> Modifier = { Modifier },
    privateModifier: Modifier = Modifier,
    transports: Map<String, String> = emptyMap(),
    showDnsProvider: Boolean = true,
) {
    RoutingActionSelector(
        selected = config.finalAction,
        engines = engines,
        directAllowed = directAllowed,
        label = actionLabel,
        enabled = enabled,
        modifierFor = actionModifier,
        transports = transports,
        onSelect = onFinalAction,
    )
    if (showDnsProvider) RoutingDnsProviderSelector(config.dnsProvider, onDnsProvider, enabled)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(privateLabel, Modifier.weight(1f))
        Switch(
            checked = config.privateDirect,
            enabled = enabled && directAllowed,
            onCheckedChange = onPrivateDirect,
            modifier = privateModifier,
        )
    }
}
