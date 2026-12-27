package ru.ozero.desktop.vpn.windows

import ru.ozero.desktop.vpn.forwarder.HevPrivilegedProvider
import ru.ozero.desktop.vpn.forwarder.HevPrivilegedStartRequest
import ru.ozero.desktop.vpn.forwarder.HevProcessHandle
import ru.ozero.desktop.vpn.forwarder.HevRuntimePlatform
import ru.ozero.desktop.vpn.forwarder.HevRuntimeResolver
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.windows.service.WindowsAutoGuard
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerClient
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerProtocol
import java.util.UUID

class WindowsHevPrivilegedProvider internal constructor(
    private val broker: WindowsNetworkBrokerClient,
    private val guard: WindowsAutoGuard? = null,
) : HevPrivilegedProvider {
    constructor() : this(WindowsNetworkBrokerClient.shared)

    override fun start(request: HevPrivilegedStartRequest): HevProcessHandle =
        throw IllegalStateException("Windows HEV must start with a broker-owned route plan")

    override fun start(request: HevPrivilegedStartRequest, routePlan: RoutePlan): HevProcessHandle {
        check(System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
            "Windows HEV provider can run only on Windows"
        }
        require(request.runtime == HevRuntimeResolver.current()) { "Windows HEV runtime identity is not pinned" }
        require(request.runtime.platform == HevRuntimePlatform.WINDOWS_X86_64 && request.socketMark == null) {
            "Windows HEV request has an unsupported runtime or socket mark"
        }
        require(routePlan.interfaceName == request.tunnel.interfaceName && routePlan.mtu == request.tunnel.mtu) {
            "Windows HEV route plan must match the typed tunnel settings"
        }
        val leaseId = UUID.randomUUID()
        val token = guard?.beginStart(leaseId)
        return try {
            broker.startHevSession(
                WindowsNetworkBrokerProtocol.Request.StartHev(
                    requestId = UUID.randomUUID(),
                    leaseId = leaseId,
                    proxyHost = request.proxyEndpoint.host,
                    proxyPort = request.proxyEndpoint.port,
                    socksCredentials = request.socksCredentials,
                    interfaceName = request.tunnel.interfaceName,
                    mtu = request.tunnel.mtu,
                    ipv4Address = request.tunnel.ipv4Address,
                    ipv6Address = request.tunnel.ipv6Address,
                    udpMode = request.tunnel.udpMode.name == "UDP",
                    wintunRingCapacityBytes = request.tunnel.wintunRingCapacityBytes,
                    startupGraceMillis = request.tunnel.startupGraceMillis,
                    routePlan = routePlan,
                    guardToken = token,
                    autoProtected = guard != null,
                ),
                guard,
            )
        } catch (failure: Throwable) {
            guard?.startFailed(leaseId)
            throw failure
        }
    }
}
