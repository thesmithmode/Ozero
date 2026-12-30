package ru.ozero.desktop.engines.gfvpn

import org.json.JSONArray
import org.json.JSONObject
import ru.ozero.desktop.vpn.core.SocksCredentials

/**
 * Builds the child-process configuration for one node. Every runtime exposes only an authenticated
 * SOCKS5 listener on 127.0.0.1; Ozero's policy TUN consumes that listener.
 */
object GfVpnRuntimeConfigs {
    const val LOOPBACK: String = "127.0.0.1"
    private const val DEFAULT_WG_MTU = 1280
    private const val WG_KEEPALIVE_SECONDS = 25
    private const val TUNNEL_DNS = "1.1.1.1"

    fun build(
        node: GfVpnNode,
        socksPort: Int,
        credentials: SocksCredentials,
        ipv6Enabled: Boolean = true,
    ): String = when (node.protocol.runtime) {
        GfVpnRuntimeKind.XRAY -> xray(node, socksPort, credentials)
        GfVpnRuntimeKind.HYSTERIA -> hysteria(node, socksPort, credentials)
        GfVpnRuntimeKind.SINGBOX -> singbox(node, socksPort, credentials, ipv6Enabled)
    }

    fun xray(node: GfVpnNode, socksPort: Int, credentials: SocksCredentials): String {
        require(node.protocol.runtime == GfVpnRuntimeKind.XRAY) { "Node is not an Xray node" }
        val inbound = JSONObject()
            .put("tag", "socks-in")
            .put("listen", LOOPBACK)
            .put("port", socksPort)
            .put("protocol", "socks")
            .put(
                "settings",
                JSONObject()
                    .put("auth", "password")
                    .put(
                        "accounts",
                        JSONArray().put(
                            JSONObject().put("user", credentials.username).put("pass", credentials.password),
                        ),
                    )
                    .put("udp", true)
                    .put("ip", LOOPBACK),
            )
        val proxy = JSONObject()
            .put("tag", "proxy")
            .put("protocol", node.protocol.scheme)
            .put("settings", xraySettings(node))
            .put("streamSettings", xrayStream(node))
        return JSONObject()
            .put("log", JSONObject().put("loglevel", "warning"))
            .put("inbounds", JSONArray().put(inbound))
            .put("outbounds", JSONArray().put(proxy))
            .toString()
    }

    private fun xraySettings(node: GfVpnNode): JSONObject = when (node.protocol) {
        GfVpnProtocol.TROJAN -> JSONObject().put(
            "servers",
            JSONArray().put(JSONObject().put("address", node.host).put("port", node.port).put("password", node.secret)),
        )
        GfVpnProtocol.VMESS -> vnext(
            node,
            JSONObject().put("id", node.secret).put("alterId", node.alterId)
                .put("security", node.encryption.ifEmpty { "auto" }),
        )
        else -> vnext(
            node,
            JSONObject().put("id", node.secret).put("encryption", "none").apply {
                if (node.flow.isNotEmpty()) put("flow", node.flow)
            },
        )
    }

    private fun vnext(node: GfVpnNode, user: JSONObject): JSONObject = JSONObject().put(
        "vnext",
        JSONArray().put(
            JSONObject().put("address", node.host).put("port", node.port).put("users", JSONArray().put(user)),
        ),
    )

    private fun xrayStream(node: GfVpnNode): JSONObject {
        require(!node.unsupportedXhttp) { "Некорректные или неподдерживаемые параметры XHTTP" }
        val stream = JSONObject().put("network", node.network).put("security", node.security)
        when (node.network) {
            "ws" -> stream.put("wsSettings", pathHost(node))
            "httpupgrade" -> stream.put("httpupgradeSettings", pathHost(node))
            "xhttp" -> stream.put(
                "xhttpSettings",
                pathHost(node).apply {
                    val settings = node.xhttpSettings
                    put("mode", ru.ozero.enginescore.XhttpSettings.parse(settings?.mode ?: node.mode, null).mode)
                    settings?.noGRPCHeader?.let { put("noGRPCHeader", it) }
                    settings?.noSSEHeader?.let { put("noSSEHeader", it) }
                    settings?.xPaddingObfsMode?.let { put("xPaddingObfsMode", it) }
                },
            )
            "grpc" -> stream.put(
                "grpcSettings",
                JSONObject().put("serviceName", node.serviceName).put("multiMode", node.mode == "multi").apply {
                    if (node.grpcAuthority.isNotEmpty()) put("authority", node.grpcAuthority)
                },
            )
            else -> if (node.headerType == "http") {
                stream.put(
                    "tcpSettings",
                    JSONObject().put(
                        "header",
                        JSONObject().put("type", "http").put(
                            "request",
                            JSONObject()
                                .put("path", JSONArray().put(node.path.ifEmpty { "/" }))
                                .put(
                                    "headers",
                                    JSONObject().put(
                                        "Host",
                                        JSONArray().put(
                                            node.hostHeader.ifEmpty {
                                                node.host
                                            }
                                        )
                                    )
                                ),
                        ),
                    ),
                )
            }
        }
        when (node.security) {
            "tls" -> stream.put("tlsSettings", tls(node))
            "reality" -> stream.put(
                "realitySettings",
                JSONObject()
                    .put("serverName", node.sni)
                    .put("fingerprint", node.fingerprint.ifEmpty { "chrome" })
                    .put("publicKey", node.publicKey)
                    .put("shortId", node.shortId)
                    .put("spiderX", node.spiderX),
            )
        }
        return stream
    }

    private fun tls(node: GfVpnNode): JSONObject = JSONObject().apply {
        put("serverName", node.sni.ifEmpty { node.hostHeader.ifEmpty { node.host } })
        if (node.fingerprint.isNotEmpty()) put("fingerprint", node.fingerprint)
        if (node.alpn.isNotEmpty()) put("alpn", JSONArray(node.alpn))
        // Xray 26 removed allowInsecure; an explicit certificate pin is the only supported override.
        if (node.pinSha256.isNotEmpty()) put("pinnedPeerCertSha256", node.pinSha256)
        if (node.verifyName.isNotEmpty()) put("verifyPeerCertByName", node.verifyName)
    }

    private fun pathHost(node: GfVpnNode): JSONObject =
        JSONObject().put("path", node.path.ifEmpty { "/" }).put("host", node.hostHeader)

    fun hysteria(node: GfVpnNode, socksPort: Int, credentials: SocksCredentials): String {
        require(node.protocol == GfVpnProtocol.HYSTERIA2) { "Node is not a hysteria2 node" }
        val host = if (':' in node.host) "[" + node.host + "]" else node.host
        // hysteria2 checks pinSHA256 only after skipping CA verification, so a pin implies insecure CA mode.
        val tls = JSONObject()
            .put("sni", node.sni.ifEmpty { node.host })
            .put("insecure", node.insecure || node.pinSha256.isNotEmpty())
        if (node.pinSha256.isNotEmpty()) tls.put("pinSHA256", node.pinSha256)
        val config = JSONObject()
            .put("server", host + ":" + node.portSpec)
            .put("auth", node.secret)
            .put("tls", tls)
            .put(
                "socks5",
                JSONObject()
                    .put("listen", LOOPBACK + ":" + socksPort)
                    .put("username", credentials.username)
                    .put("password", credentials.password),
            )
            .put("lazy", false)
        if (node.obfs == "salamander") {
            config.put(
                "obfs",
                JSONObject()
                    .put("type", "salamander")
                    .put("salamander", JSONObject().put("password", node.obfsPassword)),
            )
        }
        return config.toString()
    }

    fun singbox(
        node: GfVpnNode,
        socksPort: Int,
        credentials: SocksCredentials,
        ipv6Enabled: Boolean = true,
    ): String {
        require(node.protocol == GfVpnProtocol.WIREGUARD) { "Node is not a WireGuard node" }
        val peer = JSONObject()
            .put("address", node.host)
            .put("port", node.port)
            .put("public_key", node.publicKey)
            .put("allowed_ips", JSONArray(if (ipv6Enabled) listOf("0.0.0.0/0", "::/0") else listOf("0.0.0.0/0")))
            .put("persistent_keepalive_interval", WG_KEEPALIVE_SECONDS)
        if (node.reserved.isNotEmpty()) peer.put("reserved", JSONArray(node.reserved))
        val addresses = if (ipv6Enabled) node.localAddresses else node.localAddresses.filter { ':' !in it }
        require(ipv6Enabled || addresses.isNotEmpty()) { "WireGuard requires an IPv4 local address" }
        val endpoint = JSONObject()
            .put("type", "wireguard")
            .put("tag", "wg")
            .put("system", false)
            .put("mtu", if (node.mtu > 0) node.mtu else DEFAULT_WG_MTU)
            .put("address", JSONArray(addresses))
            .put("private_key", node.secret)
            .put("peers", JSONArray().put(peer))
        val inbound = JSONObject()
            .put("type", "socks")
            .put("tag", "socks-in")
            .put("listen", LOOPBACK)
            .put("listen_port", socksPort)
            .put(
                "users",
                JSONArray().put(
                    JSONObject().put("username", credentials.username).put("password", credentials.password),
                ),
            )
        val servers = JSONArray()
        servers.put(
            JSONObject()
                .put("type", "udp")
                .put("tag", "tunnel")
                .put("server", TUNNEL_DNS)
                .put("detour", "wg"),
        )
        val dns = JSONObject().put("servers", servers).put("final", "tunnel")
        if (!ipv6Enabled) dns.put("strategy", "ipv4_only")
        return JSONObject()
            .put("log", JSONObject().put("level", "warn"))
            .put("dns", dns)
            .put("inbounds", JSONArray().put(inbound))
            .put("endpoints", JSONArray().put(endpoint))
            .put(
                "route",
                JSONObject().put("final", "wg").put("default_domain_resolver", "tunnel"),
            )
            .toString()
    }

    /** Command line for the runtime given the staged executable and its private config file. */
    fun command(kind: GfVpnRuntimeKind, executable: String, configFile: String): List<String> = when (kind) {
        GfVpnRuntimeKind.XRAY -> listOf(executable, "run", "-c", configFile)
        GfVpnRuntimeKind.HYSTERIA -> listOf(executable, "client", "-c", configFile, "--disable-update-check")
        GfVpnRuntimeKind.SINGBOX -> listOf(executable, "run", "-c", configFile, "--disable-color")
    }
}
