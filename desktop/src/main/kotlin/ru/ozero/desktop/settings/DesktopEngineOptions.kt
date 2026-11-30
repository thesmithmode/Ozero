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
    DesktopEngineOption.URNETWORK.name,
    DesktopEngineOption.BYEDPI.name,
    DesktopEngineOption.MASTERDNS.name,
    DesktopEngineOption.SINGBOX.name,
    DesktopEngineOption.FPTN.name,
    DesktopEngineOption.MASQUE.name,
    DesktopEngineOption.GFVPN.name,
)

/** Android app also appends TGWSS to the Home selection because it is manual-only. */
val DESKTOP_SELECTABLE_ENGINE_IDS =
    (DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY + DesktopEngineOption.OPERA.name + DesktopEngineOption.TGWSS.name).distinct()
