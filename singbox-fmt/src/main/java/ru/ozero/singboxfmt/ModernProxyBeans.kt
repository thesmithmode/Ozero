package ru.ozero.singboxfmt

/** Scalar fields allow the existing portable backup and Kryo formats to round-trip profiles. */
abstract class ModernTlsBean : AbstractBean() {
    var password: String = ""
    var sni: String = ""
    var alpn: String = ""
}

class Hysteria2Bean : ModernTlsBean() {
    var serverPorts: String = ""
    var hopInterval: String = ""
    var upMbps: Int = 0
    var downMbps: Int = 0
    var obfs: String = ""
    var obfsPassword: String = ""
    var network: String = ""
}

class TuicBean : ModernTlsBean() {
    var uuid: String = ""
    var congestionControl: String = ""
    var udpRelayMode: String = ""
    var udpOverStream: Boolean = false
    var zeroRttHandshake: Boolean = false
    var heartbeat: String = ""
    var network: String = ""
}

class AnyTlsBean : ModernTlsBean() {
    var idleSessionCheckInterval: String = ""
    var idleSessionTimeout: String = ""
    var minIdleSession: Int = 0
}

/** Accepted values are the intersection supported by the bundled cores on both platforms. */
fun ModernTlsBean.hasSupportedModernOptions(): Boolean {
    if (serverAddress.isBlank() || serverPort !in 1..65535 || password.isBlank()) return false
    if (alpn.isNotEmpty() && alpn.split(',').any { it.isBlank() || it != it.trim() }) return false
    return when (this) {
        is Hysteria2Bean -> hasSupportedHysteriaOptions()
        is TuicBean -> hasSupportedTuicOptions()
        is AnyTlsBean -> validDuration(idleSessionCheckInterval) &&
            validDuration(idleSessionTimeout) &&
            minIdleSession >= 0
        else -> false
    }
}

private val modernDuration = Regex("(?:[0-9]+(?:\\.[0-9]+)?(?:ns|us|µs|ms|s|m|h))+")
private val modernUuid = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")

private fun validDuration(value: String) = value.isEmpty() || modernDuration.matches(value)

private fun validNetwork(value: String) = value in setOf("", "tcp", "udp")

private fun Hysteria2Bean.hasSupportedHysteriaOptions(): Boolean {
    val ports = serverPorts.isEmpty() ||
        serverPorts.split(',').all { part ->
            val bounds = part.replace('-', ':').split(':')
            bounds.size in 1..2 &&
                bounds.all { it.toIntOrNull()?.let { port -> port in 1..65535 } == true } &&
                (bounds.size == 1 || bounds[0].toInt() <= bounds[1].toInt())
        }
    return ports &&
        validDuration(hopInterval) &&
        upMbps >= 0 &&
        downMbps >= 0 &&
        validNetwork(network) &&
        ((obfs.isEmpty() && obfsPassword.isEmpty()) || (obfs == "salamander" && obfsPassword.isNotEmpty()))
}

private fun TuicBean.hasSupportedTuicOptions(): Boolean =
    modernUuid.matches(uuid) &&
        congestionControl in setOf("", "cubic", "new_reno", "bbr") &&
        udpRelayMode in setOf("", "native", "quic") &&
        !(udpOverStream && udpRelayMode.isNotEmpty()) &&
        validDuration(heartbeat) &&
        validNetwork(network)
