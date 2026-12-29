package ru.ozero.desktop.vpn.windows.service

import java.io.IOException

internal class RecordingTransport(
    private val tunnelInterfaceName: String? = "OzeroWarp1",
    var failure: IOException? = null,
) : WindowsNetworkBrokerTransport {
    @Volatile var health: () -> Int? = { null }
    var acceptStop = true
    val requests = mutableListOf<WindowsNetworkBrokerProtocol.Request>()
    var closeCalls = 0
        private set
    var closeFailures = 0

    override fun exchange(
        request: WindowsNetworkBrokerProtocol.Request,
    ): WindowsNetworkBrokerProtocol.Response = exchange(request) {}

    override fun exchange(
        request: WindowsNetworkBrokerProtocol.Request,
        onStage: (String) -> Unit,
    ): WindowsNetworkBrokerProtocol.Response {
        requests += request
        onStage("request-write-complete")
        failure?.let { throw it }
        return WindowsNetworkBrokerProtocol.Response(
            requestId = request.requestId,
            ok = true,
            tunnelInterfaceName = tunnelInterfaceName,
            processExitCode = if (request is WindowsNetworkBrokerProtocol.Request.Health) health() else null,
        )
    }

    override fun stop(request: WindowsNetworkBrokerProtocol.Request.Stop): Boolean {
        requests += request
        return acceptStop
    }

    override fun close() {
        closeCalls++
        if (closeFailures > 0) {
            closeFailures--
            throw IOException("pipe close failed")
        }
    }
}
