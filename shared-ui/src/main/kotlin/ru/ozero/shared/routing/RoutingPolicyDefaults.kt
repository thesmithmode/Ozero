package ru.ozero.shared.routing

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Switch
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroupAction

data class RoutingPolicyDefaultLabels(
    val heading: String,
    val privateLabel: String,
    val current: String? = null,
)

@Composable
fun RoutingPolicyDefaultSection(
    config: RoutingConfig,
    engines: List<String>,
    directAllowed: Boolean,
    actionLabel: (RoutingGroupAction) -> String,
    labels: RoutingPolicyDefaultLabels,
    onFinalAction: (RoutingGroupAction) -> Unit,
    onDnsProvider: (DnsProvider) -> Unit,
    onPrivateDirect: (Boolean) -> Unit,
    enabled: Boolean = true,
    actionModifier: (RoutingGroupAction) -> Modifier = { Modifier },
    privateModifier: Modifier = Modifier,
    transports: Map<String, String> = emptyMap(),
    languageTag: String = "ru",
) {
    Text(labels.heading, style = MaterialTheme.typography.titleMedium)
    labels.current?.let {
        Text("$it: ${actionLabel(config.finalAction)}", style = MaterialTheme.typography.bodySmall)
    }
    RoutingPolicyDefaults(
        config = config,
        engines = engines,
        directAllowed = directAllowed,
        actionLabel = actionLabel,
        privateLabel = labels.privateLabel,
        onFinalAction = onFinalAction,
        onDnsProvider = onDnsProvider,
        onPrivateDirect = onPrivateDirect,
        enabled = enabled,
        actionModifier = actionModifier,
        privateModifier = privateModifier,
        transports = transports,
        languageTag = languageTag,
    )
}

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
    languageTag: String = "ru",
) {
    RoutingActionSelector(
        selected = config.finalAction,
        engines = engines,
        directAllowed = directAllowed,
        label = actionLabel,
        enabled = enabled,
        modifierFor = actionModifier,
        transports = transports,
        languageTag = languageTag,
        onSelect = onFinalAction,
    )
    RoutingDnsProviderSelector(config.dnsProvider, onDnsProvider, enabled, languageTag)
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
