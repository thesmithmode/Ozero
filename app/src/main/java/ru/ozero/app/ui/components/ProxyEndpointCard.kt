package ru.ozero.app.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import ru.ozero.app.R
import ru.ozero.app.ui.MainScreenTestTags
import ru.ozero.app.ui.theme.OzeroPalette
import ru.ozero.commonvpn.SwitchingTransition
import ru.ozero.commonvpn.TunnelState
import ru.ozero.enginescore.settings.TrafficMode

@Composable
fun ProxyEndpointCard(
    trafficMode: TrafficMode,
    tunnelState: TunnelState,
    switching: SwitchingTransition?,
    modifier: Modifier = Modifier,
) {
    if (trafficMode != TrafficMode.PROXY || switching != null) return
    val connected = tunnelState as? TunnelState.Connected ?: return
    val port = connected.socksPort.takeIf { it in 1..65535 } ?: return
    val endpoint = "127.0.0.1:$port"
    val clipboardManager = LocalClipboardManager.current

    Card(
        modifier = modifier
            .fillMaxWidth()
            .testTag(MainScreenTestTags.PROXY_ENDPOINT_CARD),
        colors = CardDefaults.cardColors(containerColor = OzeroPalette.GlassFill),
        shape = RoundedCornerShape(20.dp),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = stringResource(R.string.main_proxy_endpoint_title),
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                color = OzeroPalette.Text,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = stringResource(R.string.main_proxy_endpoint_type),
                        style = MaterialTheme.typography.bodyMedium,
                        color = OzeroPalette.Text,
                    )
                    Text(
                        text = stringResource(R.string.main_proxy_endpoint_host),
                        style = MaterialTheme.typography.bodyMedium,
                        color = OzeroPalette.Text,
                    )
                    Text(
                        text = stringResource(R.string.main_proxy_endpoint_port, port),
                        style = MaterialTheme.typography.bodyMedium,
                        color = OzeroPalette.Text,
                    )
                }
                TextButton(
                    onClick = { clipboardManager.setText(AnnotatedString(endpoint)) },
                ) {
                    Text(stringResource(R.string.main_proxy_endpoint_copy))
                }
            }
            Text(
                text = stringResource(R.string.main_proxy_endpoint_hint),
                style = MaterialTheme.typography.bodySmall,
                color = OzeroPalette.Text3,
            )
        }
    }
}
