package ru.ozero.desktop

import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings

internal data class GfVpnAttemptInputs(
    val settings: GfVpnV2Settings,
    val ipv6Enabled: Boolean,
    val bypassLan: Boolean,
)
