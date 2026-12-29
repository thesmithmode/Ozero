package ru.ozero.desktop.engines.singbox

import java.net.InetAddress
import ru.ozero.desktop.vpn.routing.LinuxRouteConfigurator
import ru.ozero.desktop.vpn.routing.LinuxRouteHandoverIdentity
import ru.ozero.desktop.vpn.routing.LinuxStartupGuardLease
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.routing.RouteInputs
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.routing.RoutingHostname
import ru.ozero.desktop.vpn.routing.UpstreamBypassResolver
import ru.ozero.desktop.vpn.routing.WindowsRouteConfigurator
import ru.ozero.desktop.vpn.routing.isMarkedStandaloneByeDpi

internal object PolicyTunRoutes {
    fun resolveStartupGuardedUpstreams(hosts: List<String>, ipv6Enabled: Boolean): List<String> {
        require(hosts.all(RoutingHostname::isNumericCandidate)) {
            "Startup protection requires separately scoped DNS for upstream hostnames."
        }
        // Never instantiate or call the ordinary external DoH resolver while
        // the loopback-only startup packet gate is active.
        val numericOnly = UpstreamBypassResolver(lookup = {
            throw RouteConfigurationException("Unscoped startup DNS lookup was refused")
        })
        return numericOnly.resolve(hosts, ipv6Enabled)
    }

    fun plan(
        config: SingboxPolicyTunConfig,
        hosts: List<String>,
        linux: Boolean,
        consentHandover: Boolean,
        handoverIdentity: LinuxRouteHandoverIdentity?,
    ): RoutePlan {
        hosts.forEach { route ->
            val address = RouteInputs.network(route).address
            require(!InetAddress.getByName(address.literal).isLoopbackAddress) {
                "Proxy upstream bypass must not point at a loopback interface."
            }
            val fakeIpRange = if (address.family == 4) {
                SingboxPolicyTunConfig.FAKEIP_INET4_RANGE
            } else {
                SingboxPolicyTunConfig.FAKEIP_INET6_RANGE
            }
            require(
                RouteInputs.network("${address.literal}/${fakeIpRange.substringAfter('/')}").prefix != fakeIpRange
            ) {
                "An upstream bypass route conflicts with the policy TUN FakeIP range."
            }
        }
        require("${config.dnsServerAddress}/32" !in hosts) {
            "The policy DNS server conflicts with an upstream bypass route."
        }
        return RoutePlan(
            interfaceName = config.interfaceName,
            addresses = config.addresses,
            mtu = config.mtu,
            fwmark = if (linux) RoutePlan.MARKED_PROXY_FWMARK else null,
            tunnelRoutes = if (config.bypassLan) {
                ru.ozero.desktop.vpn.routing.DesktopLanRoutePolicy.tunnelRoutes(includeIpv6 = config.ipv6Enabled)
            } else {
                buildList {
                    add("0.0.0.0/1")
                    add("128.0.0.0/1")
                    if (config.ipv6Enabled) {
                        add("::/1")
                        add("8000::/1")
                    }
                }
            },
            bypassRoutes = hosts,
            dnsServers = listOf(config.dnsServerAddress),
            bypassLan = config.bypassLan,
            externalTunnel = true,
            permittedEgressInterfaces = config.permittedEgressInterfaces,
            bridgeRouteTables = if (linux) config.bridgeRouteTables else emptyList(),
            warpTelegramRoutes = if (linux) emptyList() else config.warpTelegramRoutes,
            consentHandover = consentHandover,
            handoverIdentity = handoverIdentity,
        )
    }

    fun activate(
        config: SingboxPolicyTunConfig,
        consentHandover: Boolean,
        linux: Boolean,
        startupGuard: LinuxStartupGuardLease?,
        windowsPolicyHev: WindowsPolicyTunBridge?,
        process: PolicyTunProcess,
        handoverIdentity: LinuxRouteHandoverIdentity?,
        guardedWindows: Boolean,
    ): ResolvedPolicyTunRouteLease {
        val hosts = when {
            linux &&
                config.upstreamHosts.isEmpty() &&
                isMarkedStandaloneByeDpi("byedpi", config.linuxByeDpiLeaseId) -> emptyList()
            startupGuard != null || guardedWindows ->
                resolveStartupGuardedUpstreams(config.upstreamHosts, config.upstreamIpv6Enabled)
            else -> UpstreamBypassResolver().resolve(config.upstreamHosts, config.upstreamIpv6Enabled)
        }
        val plan = plan(config, hosts, linux, consentHandover, handoverIdentity)
        val lease = when {
            startupGuard != null -> LinuxRouteConfigurator().activateGuarded(plan, startupGuard)
            linux -> LinuxRouteConfigurator().activate(plan)
            windowsPolicyHev != null -> return windowsPolicyHev.activate(config, plan, process.exitSignal())
            else -> WindowsRouteConfigurator().activate(plan)
        }
        return ResolvedPolicyTunRouteLease(lease, hosts)
    }
}
