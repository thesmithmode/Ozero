package ru.ozero.desktop.engines.fptn

internal fun isValidDesktopFptnSniDomain(domain: String): Boolean =
    domain.length <= MAX_SNI_LENGTH && SNI_PATTERN.matches(domain)

private val SNI_PATTERN = Regex(
    "[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?" +
        "(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)*",
)

private const val MAX_SNI_LENGTH = 253
