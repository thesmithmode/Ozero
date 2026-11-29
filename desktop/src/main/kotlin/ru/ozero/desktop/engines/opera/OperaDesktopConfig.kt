package ru.ozero.desktop.engines.opera

import org.json.JSONObject

enum class OperaDesktopRegion { EU, AS, AM }
enum class OperaDesktopSelection(val argument: String) {
    FIRST("first"),
    RANDOM("random"),
    FASTEST("fastest"),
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
            val match = Regex("([A-Za-z0-9.-]+),([0-9.]+):([1-9][0-9]{0,4})").matchEntire(value)
                ?: throw IllegalArgumentException("Invalid Opera server address")
            val (host, ip, rawPort) = match.destructured
            require(host.isNotBlank()) { "Invalid Opera server host" }
            val octets = ip.split('.')
            require(octets.size == 4 && octets.all { it.toIntOrNull()?.let { octet -> octet in 0..255 } == true }) {
                "Invalid Opera server IPv4 address"
            }
            require(rawPort.toIntOrNull()?.let { port -> port in 1..65535 } == true) { "Invalid Opera server port" }
        }
    }
}
