package ru.ozero.singboxsubscription.parser

import java.net.URI
import java.net.URLDecoder
import org.json.JSONArray
import org.json.JSONObject
import ru.ozero.singboxfmt.AnyTlsBean
import ru.ozero.singboxfmt.Hysteria2Bean
import ru.ozero.singboxfmt.ModernTlsBean
import ru.ozero.singboxfmt.TuicBean

/** Strict conversion: unsupported connection options reject an entry rather than changing its meaning. */
internal object ModernProtocolParser {
    private fun decode(value: String): String = URLDecoder.decode(value.replace("+", "%2B"), "UTF-8")
    private fun query(value: String?): Map<String, String> {
        if (value.isNullOrEmpty()) return emptyMap()
        val result = linkedMapOf<String, String>()
        value.split('&').forEach {
            val pair = it.split('=', limit = 2)
            val key = decode(pair[0])
            require(key.isNotBlank() && !result.containsKey(key))
            result[key] = decode(pair.getOrElse(1) { "" })
        }
        return result
    }

    fun uri(value: String): ModernTlsBean {
        // URI's parser rejects Hysteria's standard comma/range port syntax, so parse authority separately.
        val scheme = value.substringBefore("://").lowercase()
        val remainder = value.substringAfter("://")
        val authority = remainder.substringBefore('/').substringBefore('?').substringBefore('#')
        val user = authority.substringBeforeLast('@', "")
        require(user.isNotEmpty() && '@' in authority)
        val endpoint = authority.substringAfterLast('@')
        val host: String
        val portText: String
        if (endpoint.startsWith("[")) {
            val end = endpoint.indexOf(']')
            require(end > 1)
            host = endpoint.substring(1, end)
            val tail = endpoint.substring(end + 1)
            require(tail.isEmpty() || tail.startsWith(':'))
            portText = tail.removePrefix(":")
        } else {
            host = endpoint.substringBefore(':')
            portText = endpoint.substringAfter(':', "")
            require(':' !in portText)
        }
        require(host.isNotBlank())
        val suffix = remainder.substring(authority.length).substringBefore('#')
        val parsed = URI("https://example.invalid$suffix")
        require(parsed.rawPath.isNullOrEmpty() || parsed.rawPath == "/")
        val q = query(parsed.rawQuery)
        val bean = uriBean(scheme, user, q)
        require(!bool(q["insecure"]) && !bool(q["allow_insecure"]))
        bean.serverAddress = host
        val ports = portText.ifEmpty { "443" }
        val firstPort = ports.substringBefore(',').substringBefore('-').toInt()
        require(firstPort in 1..65535)
        bean.serverPort = firstPort
        if (ports.contains(',') || ports.contains('-')) {
            require(bean is Hysteria2Bean)
            bean.serverPorts = ports
        } else {
            require(ports.toInt() == firstPort)
        }
        bean.sni = q["sni"].orEmpty()
        bean.alpn = q["alpn"].orEmpty()
        bean.name = remainder.substringAfter('#', "").let(::decode)
        return bean
    }

    private fun uriBean(scheme: String, user: String, q: Map<String, String>): ModernTlsBean =
        when (scheme) {
            "hy2", "hysteria2" -> Hysteria2Bean().apply {
                require(q.keys.all { it in setOf("sni", "obfs", "obfs-password", "insecure", "alpn") })
                password = decode(user)
                obfs = q["obfs"].orEmpty()
                obfsPassword = q["obfs-password"].orEmpty()
            }
            "tuic" -> TuicBean().apply {
                require(
                    q.keys.all {
                        it in setOf(
                            "sni", "alpn", "allow_insecure", "insecure", "congestion_control", "udp_relay_mode",
                            "udp_over_stream", "zero_rtt_handshake", "heartbeat",
                        )
                    },
                )
                require(':' in user)
                uuid = decode(user.substringBefore(':'))
                password = decode(user.substringAfter(':'))
                congestionControl = q["congestion_control"].orEmpty()
                udpRelayMode = q["udp_relay_mode"].orEmpty()
                udpOverStream = bool(q["udp_over_stream"])
                zeroRttHandshake = bool(q["zero_rtt_handshake"])
                heartbeat = q["heartbeat"].orEmpty()
            }
            "anytls" -> AnyTlsBean().apply {
                require(
                    q.keys.all {
                        it in setOf(
                            "sni", "alpn", "insecure", "allow_insecure", "idle_session_check_interval",
                            "idle_session_timeout", "min_idle_session",
                        )
                    },
                )
                password = decode(user)
                idleSessionCheckInterval = q["idle_session_check_interval"].orEmpty()
                idleSessionTimeout = q["idle_session_timeout"].orEmpty()
                minIdleSession = integer(q["min_idle_session"])
            }
            else -> error("Unknown protocol")
        }

    fun json(outbound: JSONObject): ModernTlsBean {
        val fields = outbound.keys().asSequence().associateWith { key -> jsonValue(outbound.get(key)) }
        val allowedCommon = setOf("type", "tag", "server", "server_port", "password", "tls")
        val type = fields["type"] as? String ?: error("Invalid type")
        val allowed = when (type) {
            "hysteria2" -> allowedCommon + setOf(
                "server_ports", "hop_interval", "up_mbps", "down_mbps", "obfs", "network",
            )
            "tuic" -> allowedCommon + setOf(
                "uuid", "congestion_control", "udp_relay_mode", "udp_over_stream", "zero_rtt_handshake",
                "heartbeat", "network",
            )
            "anytls" -> allowedCommon + setOf("idle_session_check_interval", "idle_session_timeout", "min_idle_session")
            else -> error("Unknown protocol")
        }
        require(fields.keys.all { it in allowed })
        require(type != "hysteria2" || !(fields.containsKey("server_port") && fields.containsKey("server_ports")))
        val tls = fields["tls"] as? Map<*, *> ?: error("TLS required")
        require(tls.keys.all { it in setOf("enabled", "server_name", "alpn", "insecure") })
        require(tls["enabled"] == true && !bool(tls["insecure"]))
        val common = mutableMapOf<String, Any?>(
            "type" to type, "name" to fields["tag"], "server" to fields["server"],
            "port" to fields["server_port"], "password" to fields["password"],
            "sni" to tls["server_name"], "alpn" to tls["alpn"],
        )
        when (type) {
            "hysteria2" -> {
                common["ports"] = fields["server_ports"]
                common["hop-interval"] = fields["hop_interval"]
                common["up"] = fields["up_mbps"]
                common["down"] = fields["down_mbps"]
                val obfs = fields["obfs"]
                if (obfs != null) {
                    require(obfs is Map<*, *> && obfs.keys.all { it in setOf("type", "password") })
                    common["obfs"] = obfs["type"]
                    common["obfs-password"] = obfs["password"]
                }
                common["network"] = fields["network"]
            }
            "tuic" -> listOf(
                "uuid", "congestion_control", "udp_relay_mode", "udp_over_stream", "zero_rtt_handshake",
                "heartbeat", "network",
            ).forEach { common[it.replace('_', '-')] = fields[it] }
            "anytls" -> listOf(
                "idle_session_check_interval", "idle_session_timeout", "min_idle_session",
            ).forEach { common[it.replace('_', '-')] = fields[it] }
        }
        return yaml(common)
    }

    fun yaml(fields: Map<String, Any?>): ModernTlsBean {
        val type = fields.text("type").lowercase()
        val common = setOf(
            "type", "name", "server", "port", "password", "sni", "servername", "alpn", "skip-cert-verify",
            "allowInsecure", "udp",
        )
        val allowed = when (type) {
            "hy2", "hysteria2" -> common + setOf(
                "ports", "hop-interval", "up", "down", "obfs", "obfs-password", "network",
            )
            "tuic" -> common + setOf(
                "uuid", "congestion-controller", "congestion-control", "udp-relay-mode", "udp-over-stream",
                "zero-rtt-handshake", "heartbeat", "network",
            )
            "anytls" -> common + setOf("idle-session-check-interval", "idle-session-timeout", "min-idle-session")
            else -> error("Unknown protocol")
        }
        validateYaml(fields, type, allowed)
        val bean: ModernTlsBean = when (type) {
            "hy2", "hysteria2" -> Hysteria2Bean().apply {
                serverPorts = fields.textList("ports")
                hopInterval = fields.text("hop-interval")
                upMbps = integer(fields["up"])
                downMbps = integer(fields["down"])
                obfs = fields.text("obfs")
                obfsPassword = fields.text("obfs-password")
                network = if (fields.containsKey("udp") && !bool(fields["udp"])) "tcp" else fields.text("network")
            }
            "tuic" -> TuicBean().apply {
                uuid = fields.text("uuid")
                congestionControl = fields.text("congestion-controller").ifEmpty { fields.text("congestion-control") }
                udpRelayMode = fields.text("udp-relay-mode")
                udpOverStream = bool(fields["udp-over-stream"])
                zeroRttHandshake = bool(fields["zero-rtt-handshake"])
                heartbeat = fields.text("heartbeat")
                network = if (fields.containsKey("udp") && !bool(fields["udp"])) "tcp" else fields.text("network")
            }
            else -> AnyTlsBean().apply {
                idleSessionCheckInterval = fields.text("idle-session-check-interval")
                idleSessionTimeout = fields.text("idle-session-timeout")
                minIdleSession = integer(fields["min-idle-session"])
            }
        }
        bean.serverAddress = fields.text("server")
        bean.serverPort = integer(fields["port"])
        if (bean is Hysteria2Bean && bean.serverPort == 0 && bean.serverPorts.isNotBlank()) {
            bean.serverPort = bean.serverPorts.substringBefore(',').substringBefore(':').substringBefore('-').toInt()
        }
        bean.name = fields.text("name")
        bean.password = fields.text("password")
        bean.sni = fields.text("sni").ifEmpty { fields.text("servername") }
        bean.alpn = fields.textList("alpn")
        return bean
    }

    private fun validateYaml(fields: Map<String, Any?>, type: String, allowed: Set<String>) {
        require(fields.keys.all { it in allowed })
        require(!bool(fields["skip-cert-verify"]) && !bool(fields["allowInsecure"]))
        require(!(fields.containsKey("sni") && fields.containsKey("servername")))
        require(!(fields.containsKey("congestion-controller") && fields.containsKey("congestion-control")))
        require(!(fields.containsKey("udp") && fields.containsKey("network")))
        if (type == "anytls" && fields.containsKey("udp")) require(bool(fields["udp"]))
    }

    private fun Map<String, Any?>.text(key: String): String = when (val value = this[key]) {
        null -> ""
        is String -> value
        else -> error("Invalid text field")
    }
    private fun Map<String, Any?>.textList(key: String): String = when (val value = this[key]) {
        null -> ""
        is String -> value
        is List<*> -> value.joinToString(",") { it as? String ?: error("Invalid list") }
        else -> error("Invalid list")
    }
    private fun integer(value: Any?): Int = when (value) {
        null -> 0
        is Int -> value
        is String -> value.toInt()
        else -> error("Invalid integer")
    }
    private fun bool(value: Any?): Boolean = when (value) {
        null, false, "false", "0", 0 -> false
        true, "true", "1", 1 -> true
        else -> error("Invalid boolean")
    }
    private fun jsonValue(value: Any?): Any? = when (value) {
        null, JSONObject.NULL -> null
        is JSONObject -> value.keys().asSequence().associateWith { jsonValue(value.get(it)) }
        is JSONArray -> (0 until value.length()).map { jsonValue(value.get(it)) }
        else -> value
    }
}
