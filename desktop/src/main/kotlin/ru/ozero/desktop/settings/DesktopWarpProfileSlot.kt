package ru.ozero.desktop.settings

import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import java.util.UUID

/** A WARP profile entry held only for the current desktop session. */
internal data class DesktopWarpProfileSlot(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val profile: DesktopWarpProfile,
)

internal fun resolveDesktopWarpProfile(
    profiles: List<DesktopWarpProfileSlot>,
    preferredId: String?,
): DesktopWarpProfileSlot? = profiles.firstOrNull { it.id == preferredId } ?: profiles.firstOrNull()

internal fun isSafeDesktopWarpProfileName(value: String): Boolean =
    value.isNotBlank() &&
        value.length <= 64 &&
        value.none { Character.isISOControl(it) || it == '/' || it == '\\' }

internal fun nextDesktopWarpProfileSlotName(existing: List<DesktopWarpProfileSlot>): String {
    val used = existing.mapNotNull { it.name.removePrefix("Ozero-").toIntOrNull() }.toSet()
    var number = 1
    while (number in used) number++
    return "Ozero-$number"
}
