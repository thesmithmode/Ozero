package ru.ozero.desktop

import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome

internal const val HANDOVER_ROUTE_CHANGED =
    "VPN изменился или его маршрут не удалось определить. Повторите подключение."
internal const val OPERA_ATTEMPT_CHANGED = "Настройки Opera изменились во время подключения. Повторите подключение."

internal fun handoverRouteChanged(autoPriority: List<String>?) = DesktopEngineStartOutcome.Failed(
    cleanupComplete = true,
    message = HANDOVER_ROUTE_CHANGED,
    errorCode = if (autoPriority == null) null else "ROUTING_POLICY_UNVERIFIED",
)

internal class DesktopStartupConsent(
    val validateSetup: Boolean,
    val helper: Boolean,
    val karing: Boolean,
    val linuxIdentity: DesktopVpnRouteOwner?,
    val expectedRoute: DesktopVpnRouteOwner?,
    val releasedRoute: DesktopVpnRouteOwner?,
)

internal fun desktopStartupConsent(
    original: DesktopVpnRouteOwner?,
    observed: Set<DesktopVpnRouteOwner>?,
    requested: Boolean,
    allowVerifiedKaring: Boolean,
    registrationRequired: Boolean,
    before: Set<DesktopVpnRouteOwner>?,
    systemVpn: Boolean,
    linux: Boolean,
    identityCapable: Boolean,
): DesktopStartupConsent? {
    val confirmed = original?.let { desktopConfirmedHandoverRoute(it, observed) }
    val changed = registrationRequired && before != observed
    val invalidRoute = !systemVpn || confirmed == null || changed
    if (original != null && invalidRoute) return null

    val single = observed?.singleOrNull()
    val effective = desktopConsentAfterRegistration(requested, registrationRequired, before, observed) &&
        (!systemVpn || confirmed?.interfaceIndex != null || single?.interfaceIndex != null)
    val karing = desktopConsentAfterRegistration(
        requested || allowVerifiedKaring, registrationRequired, before, observed,
    ) &&
        (confirmed == null || confirmed.handoverManager == "karing")
    val identity = confirmed?.takeIf { single != null && it.handoverManager in linuxManagers }
    val helper = effective && helperAllowed(systemVpn, linux, confirmed, identity, identityCapable)
    return DesktopStartupConsent(
        validateSetup = effective || karing,
        helper = helper,
        karing = karing,
        linuxIdentity = identity,
        expectedRoute = expectedConsentRoute(confirmed, single, registrationRequired, karing),
        releasedRoute = confirmed ?: single,
    )
}

private fun expectedConsentRoute(
    confirmed: DesktopVpnRouteOwner?, single: DesktopVpnRouteOwner?, registrationRequired: Boolean, karing: Boolean,
): DesktopVpnRouteOwner? = confirmed?.takeIf { karing }?.copy(handoverManager = null)
    ?: single.takeIf { registrationRequired && karing }

private val linuxManagers = setOf("network-manager", "systemd-openvpn", "systemd-wg-quick", "systemd-awg-quick")

// A Linux grant is bound to the manager and observed interface identity.
private fun helperAllowed(
    systemVpn: Boolean,
    linux: Boolean,
    confirmed: DesktopVpnRouteOwner?,
    identity: DesktopVpnRouteOwner?,
    identityCapable: Boolean,
): Boolean = !systemVpn || (!linux && confirmed == null) || (linux && identity != null && identityCapable)
