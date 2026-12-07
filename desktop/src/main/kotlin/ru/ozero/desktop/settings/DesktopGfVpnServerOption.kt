package ru.ozero.desktop.settings

import ru.ozero.desktop.engines.gfvpn.GfVpnDesktopServerCatalog

internal data class DesktopGfVpnServerOption(
    val id: String,
    val catalogGroup: String,
) {
    val label: String get() = "$catalogGroup • $id"
}

internal fun desktopGfVpnServerOptions(): List<DesktopGfVpnServerOption> =
    GfVpnDesktopServerCatalog.countries.flatMap { (catalogGroup, serverIds) ->
        serverIds.map { id -> DesktopGfVpnServerOption(id = id, catalogGroup = catalogGroup) }
    }
