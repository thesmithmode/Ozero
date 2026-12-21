package ru.ozero.app.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import ru.ozero.app.R
import ru.ozero.app.ui.MainScreenTestTags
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
    val clipboardManager = LocalClipboardManager.current
    ProxyEndpointContent(
        title = stringResource(R.string.main_proxy_endpoint_title),
        type = stringResource(R.string.main_proxy_endpoint_type),
        host = stringResource(R.string.main_proxy_endpoint_host),
        port = stringResource(R.string.main_proxy_endpoint_port, port),
        copyLabel = stringResource(R.string.main_proxy_endpoint_copy),
        hint = stringResource(R.string.main_proxy_endpoint_hint),
        onCopy = { clipboardManager.setText(AnnotatedString("127.0.0.1:$port")) },
        modifier = modifier.testTag(MainScreenTestTags.PROXY_ENDPOINT_CARD),
    )
}
