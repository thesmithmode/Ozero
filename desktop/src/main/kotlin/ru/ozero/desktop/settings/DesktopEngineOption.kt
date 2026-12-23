package ru.ozero.desktop.settings

import ru.ozero.enginescore.EngineId

typealias DesktopEngineOption = EngineId

/** Android's default priority projected onto desktop engines. */
val DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY = listOf(
    DesktopEngineOption.WARP.name,
    DesktopEngineOption.URNETWORK.name,
    DesktopEngineOption.BYEDPI.name,
    DesktopEngineOption.SINGBOX.name,
    DesktopEngineOption.FPTN.name,
    DesktopEngineOption.MASQUE.name,
)

/** gfVPN v2 is manual-only (it needs user-supplied servers); TGWSS remains unselectable until the desktop runtime owns its standalone routing lifecycle. */
val DESKTOP_SELECTABLE_ENGINE_IDS =
    (
        DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY +
            listOf(
                DesktopEngineOption.OPERA.name,
                DesktopEngineOption.URNETWORK.name,
                DesktopEngineOption.GFVPN.name,
            )
        ).distinct()

val DESKTOP_UNAVAILABLE_ENGINE_IDS = setOf(
    DesktopEngineOption.TGWSS.name,
)

// A portable saved preference is not evidence that this installation can run its engine.
internal fun desktopCanSelectEngine(id: String, gfVpnSupported: Boolean): Boolean =
    id in DESKTOP_SELECTABLE_ENGINE_IDS && (id != DesktopEngineOption.GFVPN.name || gfVpnSupported)

internal fun desktopManualEngineChipOrder(engineAutoPriority: List<String>): List<DesktopEngineOption> {
    val enginesById = DesktopEngineOption.entries.associateBy { it.name }
    return (engineAutoPriority.mapNotNull(enginesById::get) + DesktopEngineOption.entries)
        .distinct()
}

const val DESKTOP_TGWSS_BLOCKER_UI =
    "Telegram WSS пока недоступен на ПК. Подключение Telegram WSS ещё не интегрировано " +
        "в управление подключениями приложения."

internal fun desktopGfVpnRuntimeNotice(supported: Boolean, languageTag: String): String =
    DesktopStrings.get(if (supported) "desktop_gfvpn_notice" else "desktop_gfvpn_unavailable", languageTag)
