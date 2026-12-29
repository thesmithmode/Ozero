package ru.ozero.enginesingbox

internal fun RoutedProbeResult.Reason.probeFailureMessage(): String = when (this) {
    RoutedProbeResult.Reason.DNS -> "sing-box outbound DNS failed"
    RoutedProbeResult.Reason.CONNECT -> "sing-box outbound connect failed"
    RoutedProbeResult.Reason.TLS_CERTIFICATE -> "sing-box TLS certificate verification failed"
    RoutedProbeResult.Reason.TLS_HANDSHAKE -> "sing-box TLS handshake failed"
    RoutedProbeResult.Reason.TLS -> "sing-box outbound TLS failed"
    RoutedProbeResult.Reason.REMOTE_CLOSED -> "sing-box outbound closed by remote"
    RoutedProbeResult.Reason.TIMEOUT -> "sing-box outbound timed out"
    RoutedProbeResult.Reason.SOCKS_REPLY -> "sing-box SOCKS proxy rejected outbound"
    RoutedProbeResult.Reason.UNEXPECTED_RESPONSE ->
        "sing-box connectivity endpoint returned unexpected response"
    RoutedProbeResult.Reason.IO -> "sing-box outbound I/O failed"
    RoutedProbeResult.Reason.SOCKS_NOT_READY -> "sing-box SOCKS5 listener is not ready"
}
