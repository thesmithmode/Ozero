package ru.ozero.desktop.vpn.windows.service

import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import ru.ozero.desktop.engines.urnetwork.WindowsUrnetworkInterfaceConfigurator
import ru.ozero.desktop.engines.urnetwork.URNETWORK_MTU
import ru.ozero.desktop.engines.urnetwork.URNETWORK_TUN_ADDRESSES
import ru.ozero.desktop.vpn.core.PacketTunnelDevice
import ru.ozero.desktop.vpn.core.TunnelOptions
import ru.ozero.desktop.vpn.windows.WindowsTunnelConfigurator
import ru.ozero.desktop.vpn.windows.WintunConfig
import ru.ozero.desktop.vpn.windows.WintunStartupCleanupException
import ru.ozero.desktop.vpn.windows.WintunTunnel

internal class WindowsOwnedPacketDevice(
    val tunnel: PacketTunnelDevice,
    val interfaceIndex: Int,
    val awaitPacket: (Long) -> Unit,
)

internal class WindowsPacketListenerStartFailure(val retained: AutoCloseable, cause: Throwable) :
    IllegalStateException("Packet listener startup cleanup is incomplete", cause)

internal enum class WindowsPacketStartupStage {
    PACKET_RUNTIME_STARTED,
    PACKET_RUNTIME_DIRECTORY_CREATED,
    PACKET_RUNTIME_PROTECTED,
    PACKET_RUNTIME_READ,
    PACKET_RUNTIME_HASH_VERIFIED,
    PACKET_RUNTIME_READY,
    PACKET_ADAPTER_STARTED,
    PACKET_ADAPTER_READY,
    PACKET_CONFIG_STARTED,
    PACKET_CONFIG_READY,
    PACKET_LISTENER_STARTED,
    PACKET_LISTENER_READY,
}

/** Composes the protected DLL, exclusive adapter, fixed interface settings and data listener. */
internal class WindowsPacketTunnelServiceBackend(
    private val stage: (UUID) -> WindowsStagedWintun,
    private val listen: (WindowsPipeCaller, UUID, WindowsOwnedPacketDevice) -> AutoCloseable,
    private val open: (Path, TunnelOptions) -> WindowsOwnedPacketDevice = { path, options ->
        val tunnel = WintunTunnel.createExclusive(path, WintunConfig(adapterName = options.name, mtu = options.mtu))
        try {
            WindowsOwnedPacketDevice(tunnel, tunnel.interfaceIndex()) { millis ->
                tunnel.awaitPacket(Duration.ofMillis(millis))
            }
        } catch (failure: Throwable) {
            try {
                tunnel.close()
            } catch (cleanupFailure: Throwable) {
                failure.addSuppressed(cleanupFailure)
                throw WintunStartupCleanupException(failure, tunnel)
            }
            throw failure
        }
    },
    private val configurator: (Int) -> WindowsTunnelConfigurator = { index ->
        WindowsUrnetworkInterfaceConfigurator(expectedInterfaceIndex = index)
    },
    private val onStage: (WindowsPacketStartupStage) -> Unit = {},
) : WindowsPacketTunnelBackend {
    override fun start(caller: WindowsPipeCaller, leaseId: UUID, kind: WindowsPacketTunnelKind): AutoCloseable {
        caller.requireInteractiveLocal()
        val options = options(kind)
        report(WindowsPacketStartupStage.PACKET_RUNTIME_STARTED)
        val runtime = stage(leaseId)
        report(WindowsPacketStartupStage.PACKET_RUNTIME_READY)
        var device: WindowsOwnedPacketDevice? = null
        var owner: WindowsPacketTunnelResource? = null
        try {
            report(WindowsPacketStartupStage.PACKET_ADAPTER_STARTED)
            device = open(runtime.dll, options)
            report(WindowsPacketStartupStage.PACKET_ADAPTER_READY)
            val configuration = configurator(device.interfaceIndex)
            val resource = WindowsPacketTunnelResource(runtime, device.tunnel, configuration, options)
            owner = resource
            report(WindowsPacketStartupStage.PACKET_CONFIG_STARTED)
            configuration.configure(options)
            report(WindowsPacketStartupStage.PACKET_CONFIG_READY)
            report(WindowsPacketStartupStage.PACKET_LISTENER_STARTED)
            resource.listener = listen(caller, leaseId, device)
            report(WindowsPacketStartupStage.PACKET_LISTENER_READY)
            return resource
        } catch (failure: WindowsPacketListenerStartFailure) {
            val cleanup = checkNotNull(owner)
            cleanup.listener = failure.retained
            failStart(failure, cleanup)
        } catch (failure: WintunStartupCleanupException) {
            val cleanup = owner ?: WindowsPacketTunnelResource(runtime, failure.pendingCleanup, null, options)
            failStart(failure, cleanup)
        } catch (failure: Throwable) {
            val cleanup = owner ?: WindowsPacketTunnelResource(runtime, device?.tunnel, null, options)
            failStart(failure, cleanup)
        }
    }

    private fun report(stage: WindowsPacketStartupStage) {
        runCatching { onStage(stage) }
    }

    private fun failStart(failure: Throwable, cleanup: WindowsPacketTunnelResource): Nothing {
        try {
            cleanup.close()
        } catch (cleanupFailure: Throwable) {
            failure.addSuppressed(cleanupFailure)
            throw WindowsPacketStartFailure(cleanup, failure)
        }
        throw failure
    }

    internal fun options(kind: WindowsPacketTunnelKind): TunnelOptions = windowsPacketTunnelOptions(kind)
}

internal fun windowsPacketTunnelOptions(kind: WindowsPacketTunnelKind): TunnelOptions = when (kind) {
    WindowsPacketTunnelKind.FPTN -> TunnelOptions(
        name = "ozero-fptn",
        mtu = 1420,
        addresses = listOf("10.0.0.1/32", "fd00::1/126"),
    )
    WindowsPacketTunnelKind.URNETWORK -> TunnelOptions(
        name = "OzeroUrnet",
        mtu = URNETWORK_MTU,
        addresses = URNETWORK_TUN_ADDRESSES,
    )
}

/** Each step stays owned until it succeeds; later stages never run ahead of a failed step. */
internal class WindowsPacketTunnelResource(
    private val runtime: AutoCloseable,
    private val device: AutoCloseable?,
    private val configurator: WindowsTunnelConfigurator?,
    private val options: TunnelOptions,
) : AutoCloseable {
    var listener: AutoCloseable? = null
    private var interfaceCleaned = configurator == null
    private var deviceClosed = device == null
    private var runtimeClosed = false

    @Synchronized
    override fun close() {
        listener?.close()
        listener = null
        if (!interfaceCleaned) {
            checkNotNull(configurator).cleanup(options)
            interfaceCleaned = true
        }
        if (!deviceClosed) {
            checkNotNull(device).close()
            deviceClosed = true
        }
        if (!runtimeClosed) {
            runtime.close()
            runtimeClosed = true
        }
    }
}
