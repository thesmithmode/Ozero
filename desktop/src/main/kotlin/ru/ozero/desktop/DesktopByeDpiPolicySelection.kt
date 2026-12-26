package ru.ozero.desktop

import ru.ozero.desktop.engines.byedpi.ByeDpiDesktopArguments
import ru.ozero.shared.routingui.RoutingConfig

internal fun preferStandaloneByeDpiPolicy(config: RoutingConfig, args: String?): Boolean {
    if (requiresStandaloneByeDpiPolicy(config)) return true
    val options = args?.let(ByeDpiDesktopArguments::parse) ?: return false
    // The marked engine needs UDP for its engine-default DNS transport. Preserve
    // the HEV path for existing explicit no-UDP configurations.
    return "-U" !in options && "--no-udp" !in options
}
