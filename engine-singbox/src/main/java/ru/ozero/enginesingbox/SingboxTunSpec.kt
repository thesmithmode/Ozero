package ru.ozero.enginesingbox

import ru.ozero.enginescore.TunSpec

internal fun singboxTunSpec(ipv6Enabled: () -> Boolean): TunSpec = TunSpec(
    sessionName = "Sing-box",
    mtu = 9000,
    blocking = false,
    ipv4Address = "172.19.0.1",
    ipv4PrefixLength = 30,
    dnsServers = buildList {
        add("172.19.0.2")
        if (ipv6Enabled()) add("fdfe:dcba:9876::2")
    },
    allowFamilyV4 = true,
    allowFamilyV6 = ipv6Enabled(),
    ipv6Address = "fdfe:dcba:9876::1".takeIf { ipv6Enabled() },
    ipv6PrefixLength = 126,
    routeAllV4 = true,
    routeAllV6 = ipv6Enabled(),
)
