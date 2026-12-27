package ru.ozero.app.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import ru.ozero.app.ui.MainScreenTestTags
import ru.ozero.app.ui.theme.OzeroPalette

data class HomeConnectionStatusModel(
    val title: String,
    val subtitle: String?,
    val animationKey: Any? = null,
    val hideOutgoingSemantics: Boolean = false,
    val subtitleTestTag: String? = null,
)

@Composable
internal fun HomeConnectionStatus(status: HomeConnectionStatusModel, compact: Boolean) {
    AnimatedContent(
        targetState = status,
        contentKey = { it.animationKey ?: (it.title to it.subtitle) },
        transitionSpec = { fadeIn(tween(150)) togetherWith fadeOut(tween(150)) },
        label = if (compact) "compact_status" else "status",
    ) { state ->
        val semantics = if (status.hideOutgoingSemantics && state != status) {
            Modifier.clearAndSetSemantics {}
        } else {
            Modifier
        }
        val subtitleModifier = state.subtitleTestTag?.let { Modifier.testTag(it) } ?: Modifier
        Box(semantics) {
            ConnectionStatus(state.title, state.subtitle, subtitleModifier)
        }
    }
}

internal data class HomePeerValue(val title: String, val value: String, val tag: String)

internal data class HomeIpModel(
    val title: String,
    val status: ExitNodeStatus,
    val loadingText: String,
    val refreshText: String,
    val unknownText: String,
    val peer: HomePeerValue? = null,
    val onRefresh: (() -> Unit)? = null,
    val tagged: Boolean = false,
)

internal data class HomeProxyModel(
    val title: String,
    val type: String,
    val host: String,
    val port: String,
    val copyLabel: String,
    val hint: String,
    val copyValue: String,
)

@Composable
internal fun HomeIpCard(model: HomeIpModel, cardModifier: Modifier = Modifier) {
    var modifier = cardModifier
    if (model.onRefresh != null) modifier = modifier.clickable(onClick = model.onRefresh)
    if (model.tagged) modifier = modifier.testTag(MainScreenTestTags.IP_CARD)
    HomeIpCard(
        title = model.title, status = model.status, loadingText = model.loadingText,
        refreshText = model.refreshText, unknownText = model.unknownText,
        modifier = modifier, peerTitle = model.peer?.title,
        peers = {
            model.peer?.let { peer ->
                Text(
                    text = peer.value,
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = OzeroPalette.Text,
                    modifier = Modifier.testTag(peer.tag),
                )
            }
        },
    )
}

@Composable
internal fun HomeProxyCard(model: HomeProxyModel, modifier: Modifier = Modifier, onCopy: (String) -> Unit) {
    ProxyEndpointContent(
        title = model.title, type = model.type, host = model.host, port = model.port,
        copyLabel = model.copyLabel, hint = model.hint, onCopy = { onCopy(model.copyValue) },
        modifier = modifier.testTag(MainScreenTestTags.PROXY_ENDPOINT_CARD),
    )
}

@Composable
internal fun HomeIpCard(
    title: String,
    status: ExitNodeStatus,
    loadingText: String,
    refreshText: String,
    unknownText: String,
    modifier: Modifier = Modifier,
    peerTitle: String? = null,
    peers: @Composable () -> Unit = {},
) {
    ExitNodeCard(title = title, modifier = modifier, peerTitle = peerTitle, peers = peers) {
        ExitNodeStatusValue(status, loadingText, refreshText, unknownText)
    }
}

internal data class HomeCardsModel(
    val killswitchText: String? = null,
    val stagnationText: String? = null,
    val degradedText: String? = null,
    val degradedHint: String? = null,
    val ip: HomeIpModel? = null,
    val proxy: HomeProxyModel? = null,
    val onCopyProxy: (String) -> Unit = {},
    val traffic: HomeTrafficModel? = null,
)

@Composable
internal fun HomeStatusCards(
    killswitchText: String?,
    stagnationText: String?,
    degradedText: String?,
    degradedHint: String?,
    ip: HomeIpModel?,
    proxy: HomeProxyModel?,
    onCopyProxy: (String) -> Unit,
    traffic: HomeTrafficModel?,
    compact: Boolean = false,
) {
    if (killswitchText != null) {
        Text(
            text = killswitchText,
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.testTag(MainScreenTestTags.KILLSWITCH_BADGE),
        )
    }
    if (ip != null) HomeIpCard(ip, Modifier.padding(horizontal = 16.dp))
    if (proxy != null) HomeProxyCard(proxy, Modifier.padding(horizontal = 16.dp), onCopyProxy)
    if (traffic != null) HomeTrafficCard(traffic, compact, Modifier.padding(horizontal = 16.dp))
    if (stagnationText != null) {
        Text(
            text = stagnationText,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.testTag(MainScreenTestTags.STAGNATION_BADGE),
        )
    }
    if (degradedText != null && degradedHint != null) {
        Column(modifier = Modifier.testTag(MainScreenTestTags.HEALTH_DEGRADED_BADGE)) {
            Text(
                text = degradedText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
            Text(
                text = degradedHint,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
