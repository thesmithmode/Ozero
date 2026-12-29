package ru.ozero.desktop.engines.singbox

import org.json.JSONObject
import ru.ozero.desktop.vpn.routing.DesktopRoutingProxyTarget

internal interface DesktopPolicyTunOutboundTarget {
    val engineId: String
    val upstreamHosts: List<String>
    val isBridge: Boolean
    val interfaceName: String?
    val host: String?
    val port: Int?
    val parentHelperLeaseId: String?
    val linuxByeDpiLeaseId: String? get() = null
    val policyGroupId: String? get() = null
    val supportsIpv6: Boolean get() = false
    val enterpriseDns: Boolean get() = false
    fun outboundJson(): JSONObject
}

internal data class DesktopPolicyTunBridgeTarget(
    override val engineId: String,
    override val interfaceName: String,
    override val upstreamHosts: List<String>,
    override val parentHelperLeaseId: String? = null,
    override val supportsIpv6: Boolean = engineId.lowercase() in setOf("warp", "fptn", "urnetwork"),
    override val policyGroupId: String? = null,
) : DesktopPolicyTunOutboundTarget {
    init {
        require(engineId.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")))
        require(interfaceName.matches(Regex("(?i)ozero[A-Za-z0-9_.-]{0,10}")))
        require(upstreamHosts.isNotEmpty() && upstreamHosts.size <= 128)
    }
    override val isBridge: Boolean = true
    override val host: String? = null
    override val port: Int? = null
    override fun outboundJson(): JSONObject = JSONObject()
        .put("type", "bridge")
        .put("tag", "engine")
        .put("interface", interfaceName)
}

internal class DesktopPolicyTunProxyTarget(
    private val proxy: DesktopRoutingProxyTarget,
) : DesktopPolicyTunOutboundTarget {
    override val engineId: String get() = proxy.engineId
    override val upstreamHosts: List<String> get() = proxy.upstreamHosts
    override val linuxByeDpiLeaseId: String? get() = proxy.linuxByeDpiLeaseId
    override val isBridge: Boolean = false
    override val interfaceName: String? = null
    override val host: String get() = proxy.endpointHost
    override val port: Int get() = proxy.endpointPort
    override val parentHelperLeaseId: String? = null
    override val supportsIpv6: Boolean get() = engineId.lowercase() in IPV6_PROXY_ENGINES
    override fun outboundJson(): JSONObject = JSONObject(proxy.singboxOutboundJson())

    private companion object {
        val IPV6_PROXY_ENGINES = setOf("singbox", "masque", "byedpi-singbox")
    }
}
