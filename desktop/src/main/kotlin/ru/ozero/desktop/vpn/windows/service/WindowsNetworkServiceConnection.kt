package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Memory
import com.sun.jna.Pointer
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.UUID
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkServiceHost.PIPE_WAIT
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkServiceHost.WinApi
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkServiceHost.decodeRequestFrameBody

private const val ERROR_PIPE_CONNECTED = 535
private const val ERROR_PIPE_LISTENING = 536

internal fun WinApi.serveOnePipe(leases: WindowsNetworkBrokerOperations, journal: WindowsNetworkServiceJournal) {
    WindowsNetworkServiceConnection(this, leases, journal).serve()
}

private class WindowsNetworkServiceConnection(
    private val api: WinApi,
    private val leases: WindowsNetworkBrokerOperations,
    private val journal: WindowsNetworkServiceJournal,
) {
    private val connectionId = UUID.randomUUID()
    private var clientProcessId: Int? = null
    private var requestId: UUID? = null
    private var caller: WindowsPipeCaller? = null
    private val pipeIo get() = api.pipeIo

    private fun trace(stage: String) {
        runCatching { journal.recordHealthRpcTrace(connectionId, clientProcessId, requestId, stage) }
    }

    fun serve() {
        trace("caller-discovery-entered")
        val allowedCaller = pipeIo.activeConsoleCaller() ?: run {
            trace("caller-discovery-missing")
            Thread.sleep(1_000)
            return
        }
        trace("caller-discovery-complete")
        trace("pipe-create-entered")
        val pipe = pipeIo.createPipeForCaller(allowedCaller)
        api.activePipeGuard.publish(pipe)
        trace("pipe-created")
        try {
            serveConnected(pipe, allowedCaller)
        } catch (_: IOException) {
            // EOF releases the service-owned lease associated with this process identity.
        } finally {
            WindowsNetworkPipeCleanup.close(
                caller = caller,
                releaseOwner = leases::releaseAfterPipeDisconnect,
                recordFailure = journal::recordFailure,
                traceClosed = { trace("pipe-closed") },
                disconnect = { pipeIo.disconnect(pipe) },
                closeHandle = { api.activePipeGuard.close(pipe, pipeIo::close) },
                clearActivePipe = pipeIo::clearActivePipe,
            )
        }
    }

    private fun serveConnected(pipe: Pointer, allowedCaller: WindowsPipeCaller) {
        if (!pipeIo.awaitClient(pipe) || api.stopRequested.get()) return
        trace("client-connected")
        val authenticatedProcessId = pipeIo.clientProcessId(pipe)
        clientProcessId = authenticatedProcessId
        trace("client-process-identified")
        trace("blocking-mode-reset-entered")
        val pipeMode = Memory(4)
        pipeMode.setInt(0, PIPE_WAIT)
        check(
            api.nativeCalls.kernelInt(
                "SetNamedPipeHandleState",
                arrayOf(pipe, pipeMode, Pointer.NULL, Pointer.NULL),
            ) != 0
        ) { "Could not restore blocking mode on the connected broker pipe" }
        trace("blocking-mode-reset-complete")
        val input = DataInputStream(pipeIo.input(pipe))
        val output = DataOutputStream(pipeIo.output(pipe))
        readRequests(pipe, allowedCaller, authenticatedProcessId, input, output)
    }

    private fun readRequests(
        pipe: Pointer,
        allowedCaller: WindowsPipeCaller,
        authenticatedProcessId: Int,
        input: DataInputStream,
        output: DataOutputStream,
    ) {
        while (true) {
            requestId = null
            trace("frame-length-read-entered")
            val frameLength = WindowsNetworkBrokerProtocol.readFrameLength(input)
            trace("authentication-entered")
            val authenticatedCaller = pipeIo.authenticate(pipe, allowedCaller, authenticatedProcessId)
            trace("authentication-complete")
            if (caller == null) caller = authenticatedCaller
            require(caller == authenticatedCaller) {
                "Named-pipe caller identity changed during the connection"
            }
            trace("frame-read-entered")
            val request = decodeRequestFrameBody(input, frameLength)
            requestId = request.requestId
            respond(pipe, output, authenticatedCaller, request)
        }
    }

    private fun respond(
        pipe: Pointer,
        output: DataOutputStream,
        authenticatedCaller: WindowsPipeCaller,
        request: WindowsNetworkBrokerProtocol.Request,
    ) {
        fun traceHealth(stage: String) {
            if (request is WindowsNetworkBrokerProtocol.Request.Health) trace(stage)
        }
        traceHealth("health-request-decoded")
        traceHealth("request-handler-entered")
        val handler = BrokerRequestHandler(leases, journal, authenticatedCaller, request)
        val response = try {
            handler.execute()
        } catch (failure: Throwable) {
            traceHealth("request-handler-failed")
            handler.failureResponse(failure)
        }
        traceHealth("request-handler-complete")
        traceHealth("response-write-entered")
        WindowsNetworkBrokerProtocol.writeFrame(output, WindowsNetworkBrokerProtocol.encode(response))
        traceHealth("response-written")
        traceHealth("response-flush-entered")
        pipeIo.flush(pipe)
        traceHealth("response-flush-complete")
    }
}

internal fun WinApi.awaitPipeClient(pipe: Pointer): Boolean {
    while (!stopRequested.get()) {
        val connected = nativeCalls.kernelInt("ConnectNamedPipe", arrayOf(pipe, Pointer.NULL)) != 0
        if (connected) return true
        when (nativeCalls.lastError()) {
            ERROR_PIPE_CONNECTED -> return true
            ERROR_PIPE_LISTENING -> Thread.sleep(50)
            else -> return false
        }
    }
    return false
}
