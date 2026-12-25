package ru.ozero.desktop.vpn.routing

import ru.ozero.shared.routingui.RoutingConfig

typealias RoutingRuleSetFiles = ru.ozero.shared.routing.RoutingRuleSetFiles
typealias CompiledRouting = ru.ozero.shared.routing.CompiledRouting

/** Desktop preparation runs synchronously before the tunnel owns routing policy. */
internal interface DesktopRuleSetPreparation {
    fun prepare(config: RoutingConfig)
}

object RoutingConfigSingboxCompiler {
    fun compile(
        config: RoutingConfig,
        activeEngine: DesktopRoutingEngineOutbound,
        engineOutbounds: Map<String, DesktopRoutingEngineOutbound> = emptyMap(),
        files: RoutingRuleSetFiles = ru.ozero.shared.routing.RoutingRuleSetFiles.None,
        fakeipServerTag: String,
        directDnsServerTag: String,
        resolveServerTag: String? = null,
        probeHosts: List<String> = emptyList(),
        directAllowed: Boolean = true,
        directOutboundTag: String = "direct",
        blockOutboundTag: String = "block",
    ): CompiledRouting = ru.ozero.shared.routing.RoutingConfigSingboxCompiler.compile(
        config, activeEngine, engineOutbounds, files, fakeipServerTag, directDnsServerTag,
        resolveServerTag, probeHosts, directAllowed, directOutboundTag, blockOutboundTag,
    )

    const val DIRECT_UNAVAILABLE = ru.ozero.shared.routing.RoutingConfigSingboxCompiler.DIRECT_UNAVAILABLE
}
