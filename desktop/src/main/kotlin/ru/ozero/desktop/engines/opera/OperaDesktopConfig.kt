package ru.ozero.desktop.engines.opera

import org.json.JSONObject

enum class OperaDesktopRegion { EU, AS, AM }
enum class OperaDesktopSelection(val argument: String) {
    FIRST("first"),
    RANDOM("random"),
    FASTEST("fastest"),
}

data class OperaServerAddress(val host: String, val ipv4: String, val port: Int) {
    fun toStoredValue(): String = "$host,$ipv4:$port"

    companion object {
        const val MAX_STORED_LENGTH = 512

        fun parse(value: String): OperaServerAddress {
            require(value.length <= MAX_STORED_LENGTH) { "Opera server address is too long" }
            val match = Regex("([A-Za-z0-9.-]+),([0-9.]+):([1-9][0-9]{0,4})").matchEntire(value)
                ?: throw IllegalArgumentException("Invalid Opera server address")
            val (host, ipv4, rawPort) = match.destructured
            require(host.isNotBlank()) { "Invalid Opera server host" }
            val octets = ipv4.split('.')
            require(octets.size == 4 && octets.all { it.toIntOrNull()?.let { octet -> octet in 0..255 } == true }) {
                "Invalid Opera server IPv4 address"
            }
            val port = rawPort.toIntOrNull()
                ?.takeIf { it in 1..65535 }
                ?: throw IllegalArgumentException("Invalid Opera server port")
            return OperaServerAddress(host, ipv4, port)
        }

        fun fromFields(host: String, ipv4: String, port: String): OperaServerAddress {
            val cleanHost = host.trim()
            val cleanIpv4 = ipv4.trim()
            val cleanPort = port.trim()
            require(cleanHost.isNotEmpty() && cleanIpv4.isNotEmpty() && cleanPort.isNotEmpty()) {
                "Complete all Opera server fields"
            }
            return parse("$cleanHost,$cleanIpv4:$cleanPort")
        }
    }
}

data class OperaDesktopConfig(
    val region: OperaDesktopRegion = OperaDesktopRegion.EU,
    val selection: OperaDesktopSelection = OperaDesktopSelection.FASTEST,
    val alternateBootstrap: Boolean = false,
    /** Optional "hostname,ipv4:port" row matching the Android setting format. */
    val serverAddress: String? = null,
) {
    companion object {
        fun parse(json: String): OperaDesktopConfig {
            val obj = JSONObject(json)
            val region = enumValueOrThrow<OperaDesktopRegion>(obj.optString("region", "EU").uppercase())
            val selectionName = obj.optString("selection", "FASTEST").uppercase()
            val selection = enumValueOrThrow<OperaDesktopSelection>(selectionName)
            val serverAddress = obj.optString("serverAddress", "")
                .trim()
                .takeIf(String::isNotEmpty)
                ?.also(::validateServerAddress)
            return OperaDesktopConfig(
                region = region,
                selection = selection,
                alternateBootstrap = obj.optBoolean("alternateBootstrap", false),
                serverAddress = serverAddress,
            )
        }

        private inline fun <reified T : Enum<T>> enumValueOrThrow(value: String): T =
            enumValues<T>().firstOrNull { it.name == value }
                ?: throw IllegalArgumentException("Unsupported Opera option")

        private fun validateServerAddress(value: String) {
            OperaServerAddress.parse(value)
        }
    }
}
