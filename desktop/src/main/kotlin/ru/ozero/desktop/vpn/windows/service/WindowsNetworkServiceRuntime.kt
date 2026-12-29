package ru.ozero.desktop.vpn.windows.service

import ru.ozero.desktop.installedWindowsDirectSmokeRegistry
import ru.ozero.desktop.vpn.routing.WindowsRouteConfigurator
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkServiceHost.DIRECT_PIPE_PREFIX
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkServiceHost.WinApi

internal fun WinApi.startWindowsNetworkService() {
    val journal = WindowsNetworkServiceJournal()
    runCatching { journal.beginHealthRpcTrace() }
    runCatching { journal.recordStartupStage("SERVICE_STARTING") }
    val configurator = WindowsRouteConfigurator(journal)
    val warpBackend = WindowsWarpTunnelServiceBackend(
        handshake = WindowsWarpHandshake(cancelled = { handshakeCancelled() }),
    )
    val hevBackend = WindowsHevTunnelServiceBackend(
        onNativeFailure = { failure -> journal.recordFailure("HEV_NATIVE", failure) },
    )
    val packetRegistry = createPacketRegistry(hevBackend, journal)
    val classifierStager = hevBackend.classifierRuntimeStager()
    val classifierRegistry = WindowsDirectClassifierRegistry(
        stage = classifierStager::stage,
        register = WindowsDirectClassifierIdentity()::register,
        recordFailure = journal::recordFailure,
    )
    val leases = WindowsNetworkLeaseService(
        configurator,
        journal,
        warpJournal = journal,
        warpBackend = warpBackend,
        hevBackend = hevBackend,
        packetRegistry = packetRegistry,
        classifierRegistry = classifierRegistry,
        directRegistry = installedWindowsDirectSmokeRegistry { caller, id ->
            openPacketPipe(caller, DIRECT_PIPE_PREFIX + id)
        },
    )
    runServiceLoop(
        leases,
        journal,
        recoverHev = {
            classifierStager.recover()
            hevBackend.recoverBeforeNetworkRestoration()
        },
        recoverWarp = { journal.recoverWarpTunnel(warpBackend) },
        recoverNetwork = configurator::recoverServiceNetworkState,
        acceptClient = { serveOnePipe(leases, journal) },
    )
}

private fun WinApi.createPacketRegistry(
    hevBackend: WindowsHevTunnelServiceBackend,
    journal: WindowsNetworkServiceJournal,
): WindowsPacketLeaseRegistry {
    lateinit var packetRegistry: WindowsPacketLeaseRegistry
    val packetBackend = WindowsPacketTunnelServiceBackend(
        stage = { id -> hevBackend.stagePacketWintun(id) { journal.recordStartupStage(it.name) } },
        listen = { caller, leaseId, device ->
            WindowsPacketListener(
                caller, leaseId, device,
                openPipe = { openPacketPipe(caller) },
                requireOwner = { owner, id -> packetRegistry.requireOwner(owner, id) },
            ).also { it.start() }
        },
        onStage = { journal.recordStartupStage(it.name) },
    )
    packetRegistry = WindowsPacketLeaseRegistry(packetBackend)
    return packetRegistry
}
