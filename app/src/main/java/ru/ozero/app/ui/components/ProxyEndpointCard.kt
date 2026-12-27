package ru.ozero.app.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import ru.ozero.app.R
import ru.ozero.commonvpn.SwitchingTransition
import ru.ozero.commonvpn.TunnelState
import ru.ozero.enginescore.settings.TrafficMode

@Composable
internal fun proxyEndpointModel(
    trafficMode: TrafficMode,
    tunnelState: TunnelState,
    switching: SwitchingTransition?,
): HomeProxyModel? {
    if (trafficMode != TrafficMode.PROXY || switching != null) return null
    val connected = tunnelState as? TunnelState.Connected ?: return null
    val port = connected.socksPort.takeIf { it in 1..65535 } ?: return null
    return HomeProxyModel(
        title = stringResource(R.string.main_proxy_endpoint_title),
        type = stringResource(R.string.main_proxy_endpoint_type),
        host = stringResource(R.string.main_proxy_endpoint_host),
        port = stringResource(R.string.main_proxy_endpoint_port, port),
        copyLabel = stringResource(R.string.main_proxy_endpoint_copy),
        hint = stringResource(R.string.main_proxy_endpoint_hint),
        copyValue = "127.0.0.1:$port",
    )
}

@Composable
fun ProxyEndpointCard(
    trafficMode: TrafficMode,
    tunnelState: TunnelState,
    switching: SwitchingTransition?,
    modifier: Modifier = Modifier,
) {
    val model = proxyEndpointModel(trafficMode, tunnelState, switching) ?: return
    val clipboard = LocalClipboardManager.current
    HomeProxyCard(model, modifier) { clipboard.setText(AnnotatedString(it)) }
}
