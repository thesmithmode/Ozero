package ru.ozero.desktop.engines.masterdns

import org.json.JSONArray
import org.json.JSONObject
import ru.ozero.desktop.engines.singbox.PolicyTunTargetFactory
import ru.ozero.desktop.engines.singbox.PolicyTunTargetProxy
import ru.ozero.desktop.vpn.core.DesktopLoopbackPorts
import ru.ozero.desktop.vpn.core.DesktopProxyEngineFactory

internal fun createMasterDnsPolicyTargetFactory(
    neededEngineIds: Set<String>,
    configToml: String,
    resolvers: List<String>,
    ipv6Enabled: Boolean = true,
): PolicyTunTargetFactory? {
    if ("masterdns" !in neededEngineIds || configToml.isBlank() || resolvers.isEmpty()) return null
    return PolicyTunTargetFactory("masterdns") {
        val network = masterDnsNetworkPlan(resolvers, ipv6Enabled)
        val engine = DesktopProxyEngineFactory.create(DesktopProxyEngineFactory.MASTER_DNS_ID)
        val config = JSONObject()
            .put("configToml", configToml)
            .put("resolvers", JSONArray(network.resolvers))
            .put("socksPort", DesktopLoopbackPorts.allocate())
            .toString()
        PolicyTunTargetProxy.start(engine, config, network.upstreamHosts, "masterdns")
    }
}
