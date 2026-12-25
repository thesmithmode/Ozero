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

/** gfVPN v2 is manual-only (it needs user-supplied servers); TGWSS remains unselectable until the routing and installed-traffic gates in TGWSS_RELEASE_GATE.md pass. */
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

/** The menu groups transports. Profiles, live sessions and backups keep their original engine ids. */
internal fun desktopVisibleEngineId(engineId: String?): String? =
    if (engineId == DesktopEngineOption.MASQUE.name) DesktopEngineOption.WARP.name else engineId

internal fun desktopEngineForSelection(choice: String?, current: String?): String? =
    if (choice == DesktopEngineOption.WARP.name && current == DesktopEngineOption.MASQUE.name) current else choice

/** Keep saved transport order until the user explicitly moves that row. */
internal fun desktopMoveAutoChoice(priority: List<String>, id: String, delta: Int): List<String> {
    val choices = priority.distinctBy(::desktopVisibleEngineId)
    val index = choices.indexOf(id)
    if (index < 0 || (delta != -1 && delta != 1)) return priority
    val neighbor = choices.getOrNull(index + delta) ?: return priority
    val (moved, rest) = priority.partition { desktopVisibleEngineId(it) == desktopVisibleEngineId(id) }
    val target = rest.indexOf(neighbor) + if (delta > 0) 1 else 0
    return rest.toMutableList().apply { addAll(target, moved) }
}

internal val desktopVisibleEngines = DesktopEngineOption.entries.filterNot { it == DesktopEngineOption.MASQUE }

internal fun desktopManualEngineChipOrder(engineAutoPriority: List<String>): List<DesktopEngineOption> {
    val enginesById = desktopVisibleEngines.associateBy { it.name }
    return (engineAutoPriority.mapNotNull { enginesById[desktopVisibleEngineId(it)] } + desktopVisibleEngines)
        .distinct()
}

val DESKTOP_TGWSS_BLOCKER_UI: String get() = DesktopStrings.get("desktop_tg_unavailable", "ru")

internal fun desktopGfVpnRuntimeNotice(supported: Boolean, languageTag: String): String =
    DesktopStrings.get(if (supported) "desktop_gfvpn_notice" else "desktop_gfvpn_unavailable", languageTag)
