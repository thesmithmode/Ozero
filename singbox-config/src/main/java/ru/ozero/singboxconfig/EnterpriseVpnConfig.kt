package ru.ozero.singboxconfig

import ru.ozero.singboxfmt.EnterpriseVpnBean
import ru.ozero.singboxfmt.KryoSerializer

object EnterpriseVpnConfig {
    private val androidProtectSocket = Regex("@ozero-[a-zA-Z0-9-]{1,100}")

    fun profile(bean: EnterpriseVpnBean): String {
        val vpn = validatedCopy(bean)
        val healthCheck =
            if (vpn.healthCheckUrl.isEmpty()) "" else ",\"health_check_url\":${jsonString(vpn.healthCheckUrl)}"
        return """{"endpoints":[${endpoint(vpn)}]$healthCheck}"""
    }

    fun build(
        bean: EnterpriseVpnBean,
        listenPort: Int,
        ipv6Enabled: Boolean = true,
        socksUsername: String = "",
        socksPassword: String = "",
        protectPath: String? = null,
    ): String {
        val vpn = validatedCopy(bean)
        require(listenPort in 1..65535)
        requireSocksCredentials(socksUsername, socksPassword)
        require(protectPath == null || androidProtectSocket.matches(protectPath))
        val inbound = ConfigBuilder.socksInbound(listenPort, username = socksUsername, password = socksPassword)
        val runtime = RuntimeOptions(ipv6Enabled, protectPath)
        return buildString {
            append("""{"log":{"disabled":true},"inbounds":[$inbound],""")
            append(""""endpoints":[${endpoint(vpn, runtime)}],""")
            append(""""dns":{"servers":[{"type":${jsonString(vpn.protocol)},"tag":"vpn-dns","endpoint":"vpn",""")
            append(""""accept_default_resolvers":true}],"final":"vpn-dns"""")
            if (!ipv6Enabled) append(""","strategy":"ipv4_only"""")
            append("""},"route":{"final":"vpn","rules":[{"inbound":["vpn"],"action":"reject"}""")
            append(""",{"inbound":["socks-in"],"ip_cidr":["203.0.113.53/32"],"port":53,"action":"hijack-dns"}""")
            if (!ipv6Enabled) append(""",{"ip_version":6,"action":"reject"}""")
            append("]}}")
        }
    }

    private fun validatedCopy(bean: EnterpriseVpnBean): EnterpriseVpnBean =
        KryoSerializer.copy(bean).also { require(it.isValid()) { "Invalid VPN endpoint" } }

    private class RuntimeOptions(val ipv6Enabled: Boolean, val protectPath: String?)

    private fun endpoint(bean: EnterpriseVpnBean, runtime: RuntimeOptions? = null): String = buildString {
        val tag = if (runtime == null) bean.name else "vpn"
        val protectPath = runtime?.protectPath
        append("""{"tag":${jsonString(tag)},"username":${jsonString(bean.username)},""")
        append(""""password":${jsonString(bean.password)},""")
        if (protectPath != null) append(""""protect_path":${jsonString(protectPath)},""")
        if (bean.protocol == "ikev2") {
            append(""""type":"ikev2-client","server":${jsonString(bean.serverAddress)},""")
            append(""""server_port":${bean.serverPort},"remote_id":${jsonString(bean.serverName)}""")
        } else {
            if (runtime != null) append(""""external_auth_disabled":true,""")
            if (runtime?.ipv6Enabled == false) append(""""ipv6_disabled":true,""")
            append(""""type":"openconnect","server":${jsonString("https://${bean.displayAddress()}")},""")
            append(""""tls":{"server_name":${jsonString(bean.serverName)}}""")
        }
        append('}')
    }
}

internal fun requireSocksCredentials(username: String, password: String) {
    for (value in listOf(username, password)) {
        require(value.isNotBlank() && value.none(Char::isISOControl))
        val bytes = value.toByteArray(Charsets.UTF_8)
        require(bytes.size <= 255 && bytes.toString(Charsets.UTF_8) == value)
    }
}
