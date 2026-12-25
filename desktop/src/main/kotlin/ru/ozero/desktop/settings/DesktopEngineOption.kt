package ru.ozero.desktop.settings

import ru.ozero.app.ui.components.moveVisibleTransportPriorityIds
import ru.ozero.app.ui.components.visibleTransportEngineId
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.LegacyEngineMigration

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

/** Only user-selectable transports belong in desktop menus. */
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

internal fun removedDesktopEngine(id: String?): Boolean =
    LegacyEngineMigration.isRemoved(id) || id?.trim()?.uppercase().orEmpty() in DESKTOP_UNAVAILABLE_ENGINE_IDS

internal fun removedDesktopSelection(manual: String?, last: String?, priority: String?): Boolean =
    removedDesktopEngine(manual) || removedDesktopEngine(last) ||
        (manual.isNullOrBlank() && priority?.split(',')?.all(::removedDesktopEngine) == true)

// A portable saved preference is not evidence that this installation can run its engine.
internal fun desktopCanSelectEngine(id: String, gfVpnSupported: Boolean): Boolean =
    id in DESKTOP_SELECTABLE_ENGINE_IDS && (id != DesktopEngineOption.GFVPN.name || gfVpnSupported)

/** The menu groups transports. Profiles, live sessions and backups keep their original engine ids. */
internal fun desktopVisibleEngineId(engineId: String?): String? =
    visibleTransportEngineId(engineId?.takeUnless(::removedDesktopEngine))

internal fun desktopEngineForSelection(choice: String?, current: String?): String? =
    if (choice == DesktopEngineOption.WARP.name && current == DesktopEngineOption.MASQUE.name) current else choice

/** Keep saved transport order until the user explicitly moves that row. */
internal fun desktopMoveAutoChoice(priority: List<String>, id: String, delta: Int): List<String> {
    if (priority.distinctBy(::desktopVisibleEngineId).none { it == id }) return priority
    return moveVisibleTransportPriorityIds(priority, id, delta)
}

internal val desktopVisibleEngines = DesktopEngineOption.entries.filter {
    it != DesktopEngineOption.MASQUE && it.name in DESKTOP_SELECTABLE_ENGINE_IDS
}

internal fun desktopManualEngineChipOrder(engineAutoPriority: List<String>): List<DesktopEngineOption> {
    val enginesById = desktopVisibleEngines.associateBy { it.name }
    return (engineAutoPriority.mapNotNull { enginesById[desktopVisibleEngineId(it)] } + desktopVisibleEngines)
        .distinct()
}

val DESKTOP_TGWSS_BLOCKER_UI: String get() = DesktopStrings.get("desktop_tg_unavailable", "ru")

internal fun desktopGfVpnRuntimeNotice(supported: Boolean, languageTag: String): String =
    DesktopStrings.get(if (supported) "desktop_gfvpn_notice" else "desktop_gfvpn_unavailable", languageTag)
