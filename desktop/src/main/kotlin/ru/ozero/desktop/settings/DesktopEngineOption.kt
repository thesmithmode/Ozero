package ru.ozero.desktop.settings

import ru.ozero.enginescore.EngineId

/** Desktop keeps its option order and serialized names while using shared engine identity and labels. */
enum class DesktopEngineOption {
    BYEDPI,
    URNETWORK,
    WARP,
    MASTERDNS,
    SINGBOX,
    FPTN,
    OPERA,
    TGWSS,
    MASQUE,
    GFVPN;

    val engineId: EngineId = EngineId.valueOf(name)
    val displayName: String = engineId.displayName
}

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

/** TGWSS remains disabled until the desktop connection runtime owns its standalone routing lifecycle. */
val DESKTOP_SELECTABLE_ENGINE_IDS =
    (
        DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY +
            listOf(DesktopEngineOption.OPERA.name, DesktopEngineOption.URNETWORK.name)
        ).distinct()

val DESKTOP_UNAVAILABLE_ENGINE_IDS = setOf(
    DesktopEngineOption.GFVPN.name,
    DesktopEngineOption.TGWSS.name,
)

private val PLATFORM_GATED_DESKTOP_ENGINE_IDS = setOf(
    DesktopEngineOption.BYEDPI.name,
    DesktopEngineOption.URNETWORK.name,
)

fun desktopEnabledManualEngineChipIds(
    engineAutoPriority: List<String>,
    configuredEngineIds: Set<String>,
    platformSupportedEngineIds: Set<String>,
): Set<String> = (engineAutoPriority + configuredEngineIds)
    .asSequence()
    .filter { engineId -> engineId in DESKTOP_SELECTABLE_ENGINE_IDS }
    .filter { engineId ->
        engineId !in PLATFORM_GATED_DESKTOP_ENGINE_IDS || engineId in platformSupportedEngineIds
    }
    .toCollection(LinkedHashSet())

const val DESKTOP_TGWSS_RELEASE_GATE =
    "Desktop TGWSS requires connection-runtime integration and packaged platform underlay support."

const val DESKTOP_TGWSS_BLOCKER_UI =
    "TGWSS пока недоступен на ПК. На Android он запускается в standalone-режиме с внутренним WARP fallback. " +
        "В ПК-версии есть Linux underlay relay, но TGWSS ещё не подключён к desktop connection runtime; " +
        "Windows underlay helper также не включён в пакет приложения."

const val DESKTOP_GFVPN_BLOCKER_UI =
    "gfVPN сейчас доступен только на Android: desktop runtime системного туннеля для Windows и Linux отсутствует."
