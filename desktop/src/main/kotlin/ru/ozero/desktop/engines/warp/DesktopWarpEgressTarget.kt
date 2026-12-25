package ru.ozero.desktop.engines.warp

import java.util.concurrent.CompletionStage

data class DesktopWarpEgressTarget(
    val interfaceName: String,
    val mtu: Int,
    val addresses: List<String>,
    val upstreamHosts: List<String>,
    val parentHelperLeaseId: String?,
    val ready: Boolean,
    val peerHandshakeConfirmed: Boolean,
    val exitSignal: CompletionStage<Int>? = null,
) {
    init {
        require(interfaceName.matches(Regex("(?i)ozero[A-Za-z0-9_.-]{0,9}")))
        require(mtu in 576..9000)
        require(addresses.isNotEmpty())
        require(upstreamHosts.isNotEmpty())
        require(
            parentHelperLeaseId == null ||
                runCatching {
                    java.util.UUID.fromString(parentHelperLeaseId).toString() == parentHelperLeaseId
                }.getOrDefault(false)
        )
        require(ready)
    }
}
