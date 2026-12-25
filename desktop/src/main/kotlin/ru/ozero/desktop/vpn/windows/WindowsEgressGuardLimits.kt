package ru.ozero.desktop.vpn.windows

/** Shared bounds for WFP filters, owned routes and persistent recovery metadata. */
internal object WindowsEgressGuardLimits {
    const val MAX_FILTERS = 1024
    const val MAX_ROUTES = 1024
    const val MAX_RECOVERY_BYTES = 1_000_000
}
