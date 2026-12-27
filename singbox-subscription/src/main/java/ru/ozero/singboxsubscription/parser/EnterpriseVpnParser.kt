package ru.ozero.singboxsubscription.parser

import org.json.JSONTokener
import ru.ozero.singboxfmt.EnterpriseVpnBean
import ru.ozero.singboxfmt.protocolLabel

object EnterpriseVpnParser {
    private const val MAX_PROFILE_LENGTH = 16 * 1024
    private val openConnectUrl = Regex("""https://([0-9.]+)(?::([1-9][0-9]{0,4}))?""")
    private val commonFields = setOf("type", "tag", "server", "username", "password")
    private val ikeFields = commonFields + setOf("server_port", "remote_id")
    private val openConnectFields = commonFields + "tls"

    private val unicodeEscape = Regex("""\\u([0-9a-fA-F]{4})""")
    private val endpointType = Regex(""""type"\s*:\s*"(?:ikev2-client|openconnect)"""")

    internal fun matches(text: String): Boolean {
        if (text.firstOrNull { !it.isWhitespace() } != '{') return false
        val markers = if (text.length <= MAX_PROFILE_LENGTH && "\\u" in text) {
            unicodeEscape.replace(text) { it.groupValues[1].toInt(16).toChar().toString() }
        } else {
            text
        }
        return "\"endpoints\"" in markers && endpointType.containsMatchIn(markers)
    }

    fun parse(text: String): EnterpriseVpnBean? = runCatching {
        require(text.length <= MAX_PROFILE_LENGTH)
        val fields = EndpointReader(text).read()
        EnterpriseVpnBean().apply {
            when (fields["type"]) {
                "ikev2-client" -> {
                    require((ikeFields + "health_check_url").containsAll(fields.keys))
                    protocol = "ikev2"
                    serverAddress = fields.getValue("server")
                    serverPort = fields.getValue("server_port").toInt()
                    serverName = fields.getValue("remote_id")
                }
                "openconnect" -> {
                    require((openConnectFields + "health_check_url").containsAll(fields.keys))
                    val url = requireNotNull(openConnectUrl.matchEntire(fields.getValue("server")))
                    protocol = "openconnect"
                    serverAddress = url.groupValues[1]
                    serverPort = url.groupValues[2].ifEmpty { "443" }.toInt()
                    serverName = fields.getValue("tls")
                }
                else -> error("Unsupported VPN endpoint")
            }
            healthCheckUrl = fields["health_check_url"] ?: ""
            username = fields.getValue("username")
            password = fields.getValue("password")
            name = fields["tag"] ?: protocolLabel()
            require(isValid())
        }
    }.getOrNull()
}

// Android's JSONObject accepts repeated keys, comments and non-decimal numbers.
// Read this fixed shape without recursion and delegate only quoted strings to JSONTokener.
private class EndpointReader(private val input: String) {
    private var position = 0

    fun read(): Map<String, String> {
        expect('{')
        require(string() == "endpoints")
        expect(':')
        expect('[')
        expect('{')
        val fields = mutableMapOf<String, String>()
        do {
            val key = string()
            require(key !in fields && key != "health_check_url")
            expect(':')
            fields[key] = when (key) {
                "server_port" -> token(port)
                "tls" -> tlsName()
                else -> string()
            }
        } while (consume(','))
        expect('}')
        expect(']')
        if (consume(',')) {
            require(string() == "health_check_url")
            expect(':')
            fields["health_check_url"] = string()
        }
        expect('}')
        skipWhitespace()
        require(position == input.length)
        return fields
    }

    private fun tlsName(): String {
        expect('{')
        require(string() == "server_name")
        expect(':')
        val name = string()
        expect('}')
        return name
    }

    private fun string(): String = requireNotNull(JSONTokener(token(quoted)).nextValue() as? String)

    private fun token(pattern: Regex): String {
        skipWhitespace()
        val match = requireNotNull(pattern.matchAt(input, position))
        position += match.value.length
        return match.value
    }

    private fun expect(char: Char) = require(consume(char))

    private fun consume(char: Char): Boolean {
        skipWhitespace()
        if (input.getOrNull(position) != char) return false
        position++
        return true
    }

    private fun skipWhitespace() {
        while (position < input.length && input[position] in " \r\n\t") position++
    }

    companion object {
        private val quoted = Regex(""""(?:[^"\\\x00-\x1f]|\\(?:["\\/bfnrt]|u[0-9a-fA-F]{4}))*+"""")
        private val port = Regex("[1-9][0-9]{0,4}")
    }
}
