package ru.ozero.desktop.engines.warp

import java.util.concurrent.atomic.AtomicBoolean
import ru.ozero.desktop.engines.warp.DesktopWarpConnection.StartupOutcome
import ru.ozero.desktop.vpn.routing.LinuxRouteHandoverIdentity

/** Selects the startup path and applies the standalone outcome decorator. */
internal class DesktopWarpStartupSelector(
    private val platformStarter: DesktopWarpPlatformStarter,
    private val startupOutcomeProvider: ((DesktopWarpProfile, Boolean) -> StartupOutcome)?,
    private val startupOutcomeDecorator: ((DesktopWarpProfile, Boolean, StartupOutcome) -> StartupOutcome)?,
    private val egressStartupOutcomeProvider: ((DesktopWarpProfile, Boolean) -> StartupOutcome)?,
    private val standaloneConsentObserver: ((Boolean) -> Unit)?,
) {
    fun start(
        profile: DesktopWarpProfile,
        bypassLan: Boolean,
        egressOnly: Boolean,
        consentHandover: Boolean,
        ipv6Enabled: Boolean,
        policyGroupId: String?,
        handoverIdentity: LinuxRouteHandoverIdentity?,
        cancellation: AtomicBoolean,
    ): StartupOutcome = if (egressOnly) {
        egressStartupOutcomeProvider?.invoke(profile, consentHandover)
            ?: platformStarter.start(
                profile,
                bypassLan = false,
                egressOnly = true,
                consentHandover = consentHandover,
                ipv6Enabled = ipv6Enabled,
                policyGroupId = policyGroupId,
                handoverIdentity = handoverIdentity,
                cancellation = cancellation,
            )
    } else {
        standaloneConsentObserver?.invoke(consentHandover)
        val outcome = startupOutcomeProvider?.invoke(profile, bypassLan)
            ?: platformStarter.start(
                profile,
                bypassLan,
                consentHandover = consentHandover,
                ipv6Enabled = ipv6Enabled,
                cancellation = cancellation,
            )
        startupOutcomeDecorator?.invoke(profile, bypassLan, outcome) ?: outcome
    }
}
