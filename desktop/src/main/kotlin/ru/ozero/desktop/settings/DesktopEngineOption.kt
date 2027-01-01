package ru.ozero.desktop.settings

import ru.ozero.app.ui.components.moveTransportPriority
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
    "TGWSS",
)

internal fun removedDesktopEngine(id: String?): Boolean =
    LegacyEngineMigration.isRemoved(id)

internal data class DesktopStoredPriority(
    val order: List<String>,
    val valid: Boolean,
    private val requiresConfirmation: Boolean,
) {
    fun allowsAutoConnect(manual: String?, last: String?): Boolean {
        if (removedDesktopEngine(manual) || removedDesktopEngine(last)) return false
        return !requiresConfirmation || (manual != null && manual in DESKTOP_SELECTABLE_ENGINE_IDS)
    }
}

/** Derive consent and the applied order from the same entries. Defaults never replace a retired choice silently. */
internal fun parseDesktopPriority(raw: String?): DesktopStoredPriority {
    if (raw == null) {
        return DesktopStoredPriority(DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY, valid = true, requiresConfirmation = false)
    }
    val entries = raw.split(',').map(String::trim)
    val surviving = entries.filterNot(::removedDesktopEngine)
    val migrated = surviving.size != entries.size
    val known = surviving.filter { it in DESKTOP_SELECTABLE_ENGINE_IDS }.distinct()
    val maxEntries = DESKTOP_SELECTABLE_ENGINE_IDS.size + DESKTOP_UNAVAILABLE_ENGINE_IDS.size + 1
    val valid = entries.size <= maxEntries &&
        entries.distinct().size == entries.size &&
        known.size == surviving.size
    val order = if (valid || migrated) known else emptyList()
    return DesktopStoredPriority(
        order = order.ifEmpty { DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY },
        valid = valid,
        requiresConfirmation = migrated && (!valid || known.isEmpty()),
    )
}

// A portable saved preference is not evidence that this installation can run its engine.
internal fun desktopCanSelectEngine(id: String, gfVpnSupported: Boolean): Boolean =
    id in DESKTOP_SELECTABLE_ENGINE_IDS && (id != DesktopEngineOption.GFVPN.name || gfVpnSupported)

/** The menu groups transports. Profiles, live sessions and backups keep their original engine ids. */
internal fun desktopVisibleEngineId(engineId: String?): String? =
    visibleTransportEngineId(engineId?.takeUnless(::removedDesktopEngine))

internal fun desktopEngineForSelection(choice: String?, current: String?): String? =
    if (choice == DesktopEngineOption.WARP.name && current == DesktopEngineOption.MASQUE.name) current else choice

internal fun DesktopUserPreferences.withAutoEngine(
    option: DesktopEngineOption,
    enabled: Boolean,
): DesktopUserPreferences {
    val priority = if (enabled) {
        (engineAutoPriority + option.name).distinct()
    } else {
        engineAutoPriority.filterNot { it == option.name }.ifEmpty { DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY }
    }
    return copy(engineAutoPriority = priority)
}

/** Keep saved transport order until the user explicitly moves that row. */
internal fun desktopMoveAutoChoice(priority: List<String>, id: String, delta: Int): List<String> =
    moveTransportPriority(priority, id, delta)

internal val desktopVisibleEngines = DesktopEngineOption.entries.filter {
    it != DesktopEngineOption.MASQUE && it.name in DESKTOP_SELECTABLE_ENGINE_IDS
}

internal fun desktopManualEngineChipOrder(engineAutoPriority: List<String>): List<DesktopEngineOption> {
    val enginesById = desktopVisibleEngines.associateBy { it.name }
    return (engineAutoPriority.mapNotNull { enginesById[desktopVisibleEngineId(it)] } + desktopVisibleEngines)
        .distinct()
}

internal fun desktopGfVpnRuntimeNotice(supported: Boolean, languageTag: String): String =
    DesktopStrings.get(if (supported) "desktop_gfvpn_notice" else "desktop_gfvpn_unavailable", languageTag)
