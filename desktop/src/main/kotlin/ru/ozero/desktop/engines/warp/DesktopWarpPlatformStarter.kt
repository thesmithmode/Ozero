package ru.ozero.desktop.engines.warp

import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import ru.ozero.desktop.engines.warp.DesktopWarpConnection.StartupOutcome
import ru.ozero.desktop.vpn.linux.LinuxWarpSessionProvider
import ru.ozero.desktop.vpn.linux.LinuxWarpSessionStarting
import ru.ozero.desktop.vpn.routing.DesktopWarpRoutePlanFactory
import ru.ozero.desktop.vpn.routing.LinuxRouteHandoverIdentity
import ru.ozero.desktop.vpn.routing.UpstreamBypassResolver
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerClient

internal class DesktopWarpPlatformStarter(
    private val linuxWarpSessionProviderFactory: (AtomicBoolean) -> LinuxWarpSessionStarting,
    private val windowsWarpSessionStarter:
        ((String, Boolean, Boolean, (String) -> Unit) -> WindowsNetworkBrokerClient.WindowsWarpBrokerSession)?,
    private val windowsStartupStageReporter: (String) -> Unit,
    private val upstreamResolver: UpstreamBypassResolver?,
) {
    fun start(
        profile: DesktopWarpProfile,
        bypassLan: Boolean,
        egressOnly: Boolean = false,
        consentHandover: Boolean = false,
        ipv6Enabled: Boolean = true,
        policyGroupId: String? = null,
        handoverIdentity: LinuxRouteHandoverIdentity? = null,
        cancellation: AtomicBoolean,
    ): StartupOutcome {
        var linuxProvider: LinuxWarpSessionStarting? = null
        return try {
            val platform = currentWarpPlatform()
            val linux = platform == WarpHostPlatform.LINUX
            reportWindowsStartupStage("route-plan-build-started")
            val resolved = DesktopWarpRoutePlanFactory.createWithResolver(
                profile.config,
                upstreamResolver ?: UpstreamBypassResolver(),
                DesktopWarpRoutePlanFactory.Options(linux, bypassLan, egressOnly, ipv6Enabled),
            )
            reportWindowsStartupStage("route-plan-built")
            val runtimeProfile = ru.ozero.enginewarp.WarpIniBuilder.build(resolved.config)
            reportWindowsStartupStage("runtime-config-built")
            val active = when (platform) {
                WarpHostPlatform.LINUX -> linuxWarpSessionProviderFactory(cancellation).also {
                    // A stop during endpoint resolution has no pending broker lease to cancel yet.
                    if (cancellation.get()) {
                        return StartupOutcome.Failed(CancellationException("Linux WARP startup was cancelled"))
                    }
                    linuxProvider = it
                }.startWithCandidates(
                    configIni = runtimeProfile,
                    routePlan = resolved.routePlan.copy(
                        consentHandover = consentHandover,
                        policyGroupId = policyGroupId,
                        handoverIdentity = handoverIdentity,
                    ),
                    dnsServers = resolved.config.dnsServers,
                    peerEndpoints = resolved.peerEndpointCandidates,
                )
                WarpHostPlatform.WINDOWS -> (
                    windowsWarpSessionStarter ?: { config, bypass, egress, stage ->
                        WindowsNetworkBrokerClient.shared.startWarpSession(
                            config, bypass, egress, consentHandover, stage,
                        )
                    }
                    )(runtimeProfile, bypassLan, egressOnly, ::reportWindowsStartupStage)
                WarpHostPlatform.UNSUPPORTED -> throw UnsupportedOperationException(
                    "The AmneziaWG desktop runtime supports Linux and Windows x64 only.",
                )
            }
            val linuxSession = active as? LinuxWarpSessionProvider.LinuxWarpSession
            StartupOutcome.Started(
                session = active,
                interfaceName = (active as? WindowsNetworkBrokerClient.WindowsWarpBrokerSession)?.interfaceName
                    ?: resolved.interfaceName,
                upstreamHosts = resolved.upstreamHosts,
                dnsServers = resolved.config.dnsServers,
                peerHandshakeConfirmed = linuxSession?.peerHandshakeConfirmed ?: false,
                onExit = linuxSession?.onExit,
                routedSocksAllowed = if (linux) {
                    shouldEnableLinuxWarpSocks(resolved.routePlan)
                } else {
                    shouldEnableWindowsWarpSocks(resolved.routePlan)
                },
                // An egress-only adapter owns no system routes; use admitted address families.
                routedSocksIpv4Only = !hasFullWarpSocksIpv6Capability(resolved, linux, ipv6Enabled),
            )
        } catch (failure: Throwable) {
            StartupOutcome.Failed(
                failure = failure,
                pendingCleanup = linuxProvider?.takePendingCleanupSession(),
            )
        }
    }

    private fun reportWindowsStartupStage(stage: String) {
        runCatching { windowsStartupStageReporter(stage) }
    }
}
