package ru.ozero.desktop.settings

/** Desktop engine identifiers and labels mirror engines-core EngineId used by Android. */
enum class DesktopEngineOption(val displayName: String) {
    BYEDPI("ByeDPI"),
    URNETWORK("URnetwork"),
    WARP("WARP"),
    MASTERDNS("MasterDNS"),
    SINGBOX("Sing-box"),
    FPTN("FPTN"),
    OPERA("Opera Proxy"),
    TGWSS("Telegram WSS"),
    MASQUE("WARP 2 (MASQUE)"),
    GFVPN("gfVPN"),
}

val DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY = listOf(
    DesktopEngineOption.WARP.name,
    DesktopEngineOption.BYEDPI.name,
    DesktopEngineOption.MASTERDNS.name,
    DesktopEngineOption.SINGBOX.name,
    DesktopEngineOption.FPTN.name,
    DesktopEngineOption.MASQUE.name,
    DesktopEngineOption.URNETWORK.name,
)

/** TGWSS remains a visible but disabled desktop option until its runtime owns the routing lifecycle. */
val DESKTOP_SELECTABLE_ENGINE_IDS =
    (DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY + listOf(DesktopEngineOption.OPERA.name, DesktopEngineOption.URNETWORK.name)).distinct()

val DESKTOP_UNAVAILABLE_ENGINE_IDS = setOf(
    DesktopEngineOption.GFVPN.name,
    DesktopEngineOption.TGWSS.name,
)

const val DESKTOP_TGWSS_RELEASE_GATE =
    "Desktop TGWSS requires a desktop WARP SOCKS endpoint and a platform-owned protected socket route."

const val DESKTOP_TGWSS_BLOCKER_UI =
    "Telegram WSS отключён: desktop WARP пока не предоставляет SOCKS fallback, а Windows/Linux runtime " +
        "не может безопасно вывести прямые WSS сокеты через underlay."
