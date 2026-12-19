package ru.ozero.desktop.vpn.routing

/** Shared syntax for IDN-converted names, before an optional DNS root dot is restored. */
internal object RoutingHostname {
    const val MAX_LENGTH = 253
    private const val MAX_LABEL_LENGTH = 63

    fun isNumericCandidate(host: String): Boolean =
        host.contains(':') || host.all { it.isDigit() || it == '.' }

    fun isValidAscii(host: String): Boolean =
        host.length <= MAX_LENGTH &&
            host.all { it.code in 0x21..0x7e } &&
            host.split('.').all(::isValidLabel)

    private fun isValidLabel(label: String): Boolean =
        label.length in 1..MAX_LABEL_LENGTH &&
            label.first().isLetterOrDigit() &&
            label.last().isLetterOrDigit() &&
            label.all { it.isLetterOrDigit() || it == '-' }
}
