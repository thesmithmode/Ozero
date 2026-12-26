package ru.ozero.desktop.settings

import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult
import ru.ozero.enginewarp.WarpEditDraft
import ru.ozero.enginewarp.draftFromConfig
import ru.ozero.enginewarp.hasRequiredFields
import ru.ozero.enginewarp.toWarpConfig
import ru.ozero.desktop.vpn.routing.RouteInputs

internal fun editDesktopWarpProfile(
    slot: DesktopWarpProfileSlot,
    draft: WarpEditDraft,
): DesktopWarpProfileSlot? {
    val name = draft.name.trim()
    if (draft.slotId != slot.id || !isSafeDesktopWarpProfileName(name)) return null
    val original = draftFromConfig(slot.profile.config, slot.id, slot.name)
    if (draft.copy(name = slot.name) == original) return slot.copy(name = name)

    if (!hasRequiredFieldsAndValidNumbers(draft) || !validAddressFamilies(draft)) {
        return null
    }

    return try {
        val config = draft.toWarpConfig(slot.profile.config.awgParams).copy(
            accountLicense = slot.profile.config.accountLicense,
            allowedIps = slot.profile.config.allowedIps,
        )
        val candidate = slot.profile.withConfig(config)
        when (val result = DesktopWarpProfile.parse(candidate.render())) {
            is DesktopWarpProfileResult.Parsed -> slot.copy(
                name = name,
                profile = result.profile.withConfig(
                    result.profile.config.copy(
                        publicKey = config.publicKey,
                        accountLicense = config.accountLicense,
                        doHProvider = config.doHProvider,
                    ),
                ),
            )
            DesktopWarpProfileResult.InvalidProfile,
            DesktopWarpProfileResult.UnsupportedPeerConfiguration,
            DesktopWarpProfileResult.TooLarge -> null
        }
    } catch (failure: Exception) {
        DesktopApplicationExceptionLogging.recordCaught("WARP", "Validate edited WARP profile", failure)
        null
    }
}

private fun hasRequiredFieldsAndValidNumbers(draft: WarpEditDraft): Boolean =
    hasRequiredFields(draft) && validNumericFields(draft)

private fun validAddressFamilies(draft: WarpEditDraft): Boolean = try {
    RouteInputs.addressPrefix(draft.addressV4.trim()).address.family == 4 &&
        (draft.addressV6.isBlank() || RouteInputs.addressPrefix(draft.addressV6.trim()).address.family == 6)
} catch (_: IllegalArgumentException) {
    false
}

private fun validNumericFields(draft: WarpEditDraft): Boolean =
    listOf(draft.mtu, draft.keepalive, draft.jc, draft.jmin, draft.jmax, draft.s1, draft.s2)
        .all { it.trim().toIntOrNull() != null } &&
        listOf(draft.h1, draft.h2, draft.h3, draft.h4).all { it.trim().toLongOrNull() != null }
