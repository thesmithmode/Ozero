package ru.ozero.enginescore.settings

data class OperaServerAddress(val host: String, val ip: String, val port: Int) {
    companion object {
        private val format = Regex("([A-Za-z0-9.-]+),([0-9.]+):([1-9][0-9]{0,4})")

        fun parse(value: String): OperaServerAddress? {
            val match = format.matchEntire(value) ?: return null
            val (host, ip, port) = match.destructured
            val octets = ip.split('.')
            if (octets.size != 4 || octets.any { (it.toIntOrNull() ?: -1) !in 0..255 }) return null
            if (port.toInt() !in 1..65535) return null
            return OperaServerAddress(host, ip, port.toInt())
        }

        fun isValid(value: String): Boolean = parse(value) != null
    }
}
