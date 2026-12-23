package ru.ozero.desktop

import ru.ozero.desktop.vpn.core.KaringHandover

internal val testHandoverRoute = DesktopVpnRouteOwner("tun0", "Office", 7)

internal fun DesktopAppState.configureTestHandoverRoute() {
    takeoverRouteSnapshot = { setOf(testHandoverRoute) }
    karingHandover = KaringHandover(
        linuxPreflight = { null },
        snapshot = { setOf(testHandoverRoute) },
        send = { error("Unexpected Karing command") },
        windows = { false },
        pause = {},
        restorePause = {},
    )
}
