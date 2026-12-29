package ru.ozero.singboxconfig

private const val DNS_LOCAL_TAG = "dns-local"

internal fun buildFullConfig(
    proxyOutbounds: List<String>,
    probeSocksPort: Int? = null,
    dnsServers: List<String>,
    ipv6Enabled: Boolean,
    tunnelDnsOnly: Boolean = false,
    enterpriseDns: Boolean = false,
): String {
    val sb = StringBuilder()
    sb.append('{')
    sb.append(""""log":{"level":"warn","timestamp":true},""")
    sb.append(""""inbounds":[""")
    sb.append(tunInbound(ipv6Enabled))
    if (probeSocksPort != null && probeSocksPort > 0) {
        sb.append(',')
        sb.append(ConfigBuilder.socksInbound(probeSocksPort))
    }
    sb.append("""],""")
    sb.append(""""outbounds":[""")
    proxyOutbounds.forEachIndexed { i, outbound ->
        if (i > 0) sb.append(',')
        sb.append(outbound)
    }
    sb.append(""",{"type":"direct","tag":"direct"}""")
    sb.append("""],""")
    sb.append(
        if (enterpriseDns) {
            enterpriseDnsConfig(ipv6Enabled)
        } else {
            dnsConfig(dnsServers, "proxy", ipv6Enabled, tunnelDnsOnly)
        },
    )
    sb.append("\"route\":{")
    sb.append(defaultDomainResolver(ipv6Enabled, if (tunnelDnsOnly || enterpriseDns) "dns-0" else DNS_LOCAL_TAG))
    sb.append(""""final":"proxy",""")
    sb.append(""""auto_detect_interface":true,""")
    sb.append(""""rules":[{"action":"sniff"},{"protocol":"dns","action":"hijack-dns"}]""")
    sb.append('}')
    sb.append('}')
    return sb.toString()
}

internal fun buildChainFullConfig(
    socksPort: Int,
    proxyOutbounds: List<String>,
    upstream: ConfigBuilder.Upstream?,
    dnsServers: List<String>,
    ipv6Enabled: Boolean,
    tunnelDnsOnly: Boolean = false,
    enterpriseDns: Boolean = false,
): String {
    val sb = StringBuilder()
    sb.append('{')
    sb.append(""""log":{"level":"warn","timestamp":true},""")
    sb.append(""""inbounds":[""")
    sb.append(ConfigBuilder.socksInbound(socksPort))
    sb.append("""],""")
    sb.append(""""outbounds":[""")
    proxyOutbounds.forEachIndexed { i, outbound ->
        if (i > 0) sb.append(',')
        sb.append(outbound)
    }
    if (upstream != null) {
        sb.append(',')
        sb.append(socksOutbound("upstream", upstream.host, upstream.port))
    }
    sb.append(""",{"type":"direct","tag":"direct"}""")
    sb.append("""],""")
    sb.append(
        if (enterpriseDns) {
            enterpriseDnsConfig(ipv6Enabled)
        } else {
            dnsConfig(dnsServers, "proxy", ipv6Enabled, tunnelDnsOnly)
        },
    )
    sb.append("\"route\":{")
    sb.append(defaultDomainResolver(ipv6Enabled, if (tunnelDnsOnly || enterpriseDns) "dns-0" else DNS_LOCAL_TAG))
    sb.append(""""final":"proxy",""")
    sb.append(""""auto_detect_interface":true,""")
    sb.append(""""rules":[{"action":"sniff"},{"protocol":"dns","action":"hijack-dns"}]""")
    sb.append('}')
    sb.append('}')
    return sb.toString()
}

internal fun buildProbeFullConfig(
    inbounds: List<String>,
    proxyOutbounds: List<String>,
    routeRules: List<String>,
    dnsServers: List<String>,
    ipv6Enabled: Boolean,
): String {
    val sb = StringBuilder()
    sb.append('{')
    sb.append(""""log":{"level":"warn","timestamp":true},""")
    sb.append(""""inbounds":[""")
    sb.append(inbounds.joinToString(","))
    sb.append("""],""")
    sb.append(""""outbounds":[""")
    sb.append(proxyOutbounds.joinToString(","))
    sb.append(""",{"type":"direct","tag":"direct"}""")
    sb.append("""],""")
    sb.append(dnsConfig(dnsServers, detour = null, ipv6Enabled = ipv6Enabled))
    sb.append("\"route\":{")
    sb.append(defaultDomainResolver(ipv6Enabled))
    sb.append(""""final":"direct","auto_detect_interface":true,"rules":[""")
    sb.append("""{"action":"sniff"},{"protocol":"dns","action":"hijack-dns"}""")
    routeRules.forEach { rule ->
        sb.append(',')
        sb.append(rule)
    }
    sb.append(""",{"action":"reject"}]}}""")
    return sb.toString()
}

private fun defaultDomainResolver(ipv6Enabled: Boolean, tag: String = DNS_LOCAL_TAG): String =
    if (ipv6Enabled) {
        "\"default_domain_resolver\":\"$tag\","
    } else {
        "\"default_domain_resolver\":{\"server\":\"$tag\",\"strategy\":\"ipv4_only\"},"
    }

private fun tunInbound(ipv6Enabled: Boolean): String {
    val sb = StringBuilder()
    sb.append('{')
    sb.append(""""type":"tun",""")
    sb.append(""""tag":"tun-in",""")
    val addresses = if (ipv6Enabled) {
        "\"172.19.0.1/30\",\"fdfe:dcba:9876::1/126\""
    } else {
        "\"172.19.0.1/30\""
    }
    sb.append("\"address\":[$addresses],")
    sb.append(""""mtu":9000,""")
    sb.append(""""auto_route":false,""")
    sb.append(""""strict_route":false""")
    sb.append('}')
    return sb.toString()
}
