package ru.ozero.desktop.vpn.windows.service

import ru.ozero.desktop.vpn.routing.RouteConfigurationException

internal fun WindowsBrokerPacketLease.startDevice(
    kind: WindowsPacketTunnelKind,
    openData: () -> WindowsPacketClientChannel,
    report: (String) -> Unit,
): WindowsBrokerPacketSession {
    var device: WindowsBrokerPacketDevice? = null
    var channel: WindowsPacketClientChannel? = null
    try {
        report("service-start-requested")
        start(kind)
        report("service-start-accepted")
        report("data-open-started")
        val activeChannel = openData()
        report("data-open-completed")
        channel = activeChannel
        val name = when (kind) {
            WindowsPacketTunnelKind.FPTN -> "ozero-fptn"
            WindowsPacketTunnelKind.URNETWORK -> "OzeroUrnet"
        }
        val activeDevice = WindowsBrokerPacketDevice(name, activeChannel)
        device = activeDevice
        attachData(activeDevice)
        activeDevice.start()
        report("device-ready")
        return WindowsBrokerPacketSession(activeDevice, this)
    } catch (failure: Throwable) {
        val dataCleanup = device ?: channel?.let { data ->
            AutoCloseable {
                data.close()
                data.release()
            }
        } ?: retainedPacketStartCleanup(failure)
        val cleanup = WindowsPacketStartupCleanup(listOfNotNull(dataCleanup, this))
        try {
            cleanup.close()
        } catch (cleanupFailure: Throwable) {
            failure.addSuppressed(cleanupFailure)
            throw RouteConfigurationException("Windows packet tunnel cleanup is incomplete", failure, cleanup)
        }
        throw RouteConfigurationException("Windows packet tunnel could not start", failure)
    }
}

private fun retainedPacketStartCleanup(failure: Throwable): AutoCloseable? =
    (failure as? WindowsPacketStartFailure)?.retained

internal fun rollbackPacketAfterNetworkFailure(
    packet: WindowsBrokerPacketLease?,
    failure: Throwable,
): AutoCloseable? {
    packet ?: return null
    repeat(2) {
        try {
            packet.close()
            return null
        } catch (cleanupFailure: Throwable) {
            failure.addSuppressed(cleanupFailure)
        }
    }
    return packet
}
