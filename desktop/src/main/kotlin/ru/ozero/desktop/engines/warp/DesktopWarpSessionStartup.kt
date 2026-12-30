package ru.ozero.desktop.engines.warp

import java.util.concurrent.ScheduledExecutorService
import ru.ozero.desktop.vpn.linux.LinuxWarpSessionProvider
import ru.ozero.desktop.vpn.routing.DesktopWarpRoutePlanFactory
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerClient

internal object DesktopWarpSessionStartup {
    fun egressTarget(
        outcome: DesktopWarpConnection.StartupOutcome.Started,
        profile: DesktopWarpProfile,
        ipv6Enabled: Boolean,
    ): DesktopWarpEgressTarget {
        val interfaceName = outcome.interfaceName
            ?: throw IllegalStateException("WARP egress interface identity was not reported")
        return DesktopWarpEgressTarget(
            interfaceName = interfaceName,
            mtu = profile.config.mtu,
            addresses = DesktopWarpRoutePlanFactory.egressAddresses(profile.config, ipv6Enabled),
            upstreamHosts = outcome.upstreamHosts,
            parentHelperLeaseId = (outcome.session as? LinuxWarpSessionProvider.LinuxWarpSession)?.helperLeaseId,
            ready = true,
            peerHandshakeConfirmed = outcome.peerHandshakeConfirmed,
            exitSignal = outcome.onExit ?: (outcome.session as? LinuxWarpSessionProvider.LinuxWarpSession)?.onExit,
        )
    }

    fun observeExit(
        sessionGeneration: Long,
        outcome: DesktopWarpConnection.StartupOutcome.Started,
        trafficExecutor: ScheduledExecutorService,
        onExit: (Long, Int?, Throwable?) -> Unit,
    ) {
        val linuxSession = outcome.session as? LinuxWarpSessionProvider.LinuxWarpSession
        if (linuxSession != null && (outcome.onExit == null || outcome.onExit === linuxSession.onExit)) {
            linuxSession.observeExit { exitCode, failure ->
                onExit(sessionGeneration, exitCode, failure)
            }
        } else {
            val windows = outcome.session as? WindowsNetworkBrokerClient.WindowsWarpBrokerSession
            val exit = outcome.onExit ?: windows?.observeExit(trafficExecutor)
            exit?.whenComplete { exitCode, failure ->
                onExit(sessionGeneration, exitCode, failure)
            }
        }
    }
}
