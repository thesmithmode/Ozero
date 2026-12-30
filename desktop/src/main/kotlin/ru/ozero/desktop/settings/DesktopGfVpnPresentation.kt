package ru.ozero.desktop.settings

import ru.ozero.desktop.engines.gfvpn.GfVpnNode
import ru.ozero.desktop.engines.gfvpn.GfVpnProtocol
import ru.ozero.desktop.engines.gfvpn.GfVpnRuntimeKind
import ru.ozero.desktop.engines.gfvpn.GfVpnTcpLatencyProbe
import ru.ozero.desktop.vpn.core.DesktopVpnController

/** Connection status, action and label for gfVPN v2. */
internal data class DesktopGfVpnPresentation(val status: String, val connectAction: Boolean?, val label: String)

internal fun desktopGfVpnPresentation(
    state: DesktopVpnController.State,
    languageTag: String = "ru",
    canCancelStart: Boolean = false,
): DesktopGfVpnPresentation {
    fun label(key: String): String = DesktopStrings.get(key, languageTag)
    fun presentation(status: String, action: Boolean?, button: String) =
        DesktopGfVpnPresentation(label(status), action, label(button))

    return when (state) {
        DesktopVpnController.State.STOPPED ->
            presentation("main_status_disconnected", true, "desktop_gfvpn_connect")
        DesktopVpnController.State.STARTING ->
            if (canCancelStart) {
                presentation("main_status_connecting", false, "singbox_cancel")
            } else {
                presentation("main_status_connecting", null, "main_status_connecting")
            }
        DesktopVpnController.State.ACTIVE_UNVERIFIED ->
            presentation("desktop_status_checking", false, "desktop_gfvpn_disconnect")
        DesktopVpnController.State.VERIFIED ->
            presentation("desktop_gfvpn_verified", false, "desktop_gfvpn_disconnect")
        DesktopVpnController.State.STOPPING ->
            presentation("main_status_disconnecting", null, "main_status_disconnecting")
        // FAILED may still own a runner that needs cleanup before starting another connection.
        DesktopVpnController.State.FAILED ->
            presentation("desktop_gfvpn_failed", false, "desktop_gfvpn_finish_stop")
    }
}

/** Latency label: measured milliseconds, UDP nodes that a TCP handshake cannot measure, or unreachable. */
internal fun desktopGfVpnLatencyLabel(
    node: GfVpnNode,
    latencies: Map<String, Long?>,
    languageTag: String = "ru",
): String? {
    if (node.key !in latencies) return null
    val latency = latencies[node.key]
    return when {
        latency == null -> DesktopStrings.get("desktop_gfvpn_unreachable", languageTag)
        node.protocol.runtime != GfVpnRuntimeKind.XRAY && latency == GfVpnTcpLatencyProbe.UDP_UNMEASURED -> "UDP"
        else -> DesktopStrings.get("desktop_gfvpn_latency_ms", languageTag, latency)
    }
}

internal fun desktopGfVpnNodeLabel(node: GfVpnNode, latencies: Map<String, Long?>, languageTag: String): String {
    val latency = desktopGfVpnLatencyLabel(node, latencies, languageTag)?.let { " · $it" }.orEmpty()
    val address = if (node.protocol == GfVpnProtocol.WIREGUARD) {
        " · " + node.localAddresses.joinToString(", ")
    } else {
        ""
    }
    return node.label + " · " + node.protocol.scheme + address + latency
}
