package ru.ozero.desktop.settings

import ru.ozero.enginescore.EngineId

typealias DesktopEngineOption = EngineId

/** Android's default priority projected onto desktop engines; gfVPN is Android-only and TGWSS is manual-only. */
val DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY = listOf(
    DesktopEngineOption.WARP.name,
    DesktopEngineOption.URNETWORK.name,
    DesktopEngineOption.BYEDPI.name,
    DesktopEngineOption.MASTERDNS.name,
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

internal fun desktopManualEngineChipOrder(engineAutoPriority: List<String>): List<DesktopEngineOption> {
    val enginesById = DesktopEngineOption.entries.associateBy { it.name }
    return (engineAutoPriority.mapNotNull(enginesById::get) + DesktopEngineOption.entries).distinct()
}

const val DESKTOP_TGWSS_RELEASE_GATE =
    "Desktop TGWSS requires connection-runtime integration and packaged platform underlay support."

const val DESKTOP_TGWSS_BLOCKER_UI =
    "Telegram WSS пока недоступен на ПК. На Android он может работать самостоятельно с резервным " +
        "подключением через WARP. На Linux есть вспомогательный компонент для маршрутизации через туннель, " +
        "но Telegram WSS ещё не подключён к управлению подключениями приложения. " +
        "Вспомогательный компонент для Windows " +
        "пока не включён в пакет приложения."

const val DESKTOP_GFVPN_BLOCKER_UI =
    "gfVPN сейчас доступен только на Android: desktop runtime системного туннеля для Windows и Linux отсутствует."
