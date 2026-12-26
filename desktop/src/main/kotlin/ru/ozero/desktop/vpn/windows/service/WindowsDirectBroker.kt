package ru.ozero.desktop.vpn.windows.service

import java.util.UUID
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import ru.ozero.desktop.vpn.routing.RouteConfigurationException

internal interface WindowsDirectClientFlow : AutoCloseable {
    val input: DataInputStream
    val output: DataOutputStream
}

/** Opens only a classifier-bound flow under the exact live HEV lease. */
internal class WindowsDirectBroker(
    private val routeId: UUID,
    private val classifier: WindowsBrokerClassifierLease,
    private val openData: (UUID) -> WindowsPacketClientChannel = {
        WindowsNetworkBrokerClient.PipeConnection.openDirect(it)
    },
) {
    fun open(
        identity: WindowsNetworkBrokerProtocol.DirectIdentity,
        destination: WindowsNetworkBrokerProtocol.DirectDestination,
    ): WindowsBrokerDirectFlow {
        val id = UUID.randomUUID()
        val control = classifier.borrow()
        val flow = WindowsBrokerDirectFlow(routeId, id, control, classifier::reconnectAfterAbort)
        try {
            boundedDirectRequest(
                control,
                WindowsNetworkBrokerProtocol.Request.StartDirect(
                    UUID.randomUUID(), routeId, classifier.id, id, identity, destination,
                ),
            )
            flow.attach(openData(id))
            return flow
        } catch (failure: DefinitiveWindowsDirectRejection) {
            cleanupFailedStart(flow, failure)
        } catch (failure: Throwable) {
            flow.markUnknown()
            cleanupFailedStart(flow, failure)
        }
    }
}

private fun cleanupFailedStart(flow: WindowsBrokerDirectFlow, failure: Throwable): Nothing {
    try {
        flow.close()
    } catch (cleanupFailure: Throwable) {
        failure.addSuppressed(cleanupFailure)
        throw RouteConfigurationException("Windows direct flow cleanup is incomplete", failure, flow)
    }
    throw failure
}

internal class WindowsBrokerDirectFlow(
    private val routeId: UUID,
    private val id: UUID,
    private var control: WindowsBrokerPipe,
    private val reconnect: () -> WindowsBrokerPipe,
) : WindowsDirectClientFlow {
    private var data: WindowsPacketClientChannel? = null
    private var dataClosed = false
    private var stopped = false
    private var closed = false
    private var stopUnknown = false

    @Synchronized
    fun markUnknown() {
        stopUnknown = true
    }

    @Synchronized
    fun attach(channel: WindowsPacketClientChannel) {
        check(!closed && data == null) { "Direct data pipe is unavailable" }
        data = channel
    }

    val channel: WindowsPacketClientChannel
        @Synchronized get() = checkNotNull(data) { "Direct data pipe is unavailable" }

    override val input: DataInputStream get() = channel.input
    override val output: DataOutputStream get() = channel.output

    @Synchronized
    override fun close() {
        if (closed) return
        if (!dataClosed) {
            data?.close()
            data?.release()
            data = null
            dataClosed = true
        }
        if (!stopped) {
            if (stopUnknown) {
                control.close()
                control = reconnect()
                stopUnknown = false
            }
            try {
                boundedDirectRequest(
                    control, WindowsNetworkBrokerProtocol.Request.StopDirect(UUID.randomUUID(), routeId, id),
                )
                stopped = true
            } catch (failure: DefinitiveWindowsDirectRejection) {
                throw failure
            } catch (failure: Throwable) {
                stopUnknown = true
                throw failure
            }
        }
        control.close()
        closed = true
    }
}

internal class DefinitiveWindowsDirectRejection : IllegalStateException("Windows direct flow request was rejected")

private fun boundedDirectRequest(pipe: WindowsBrokerPipe, request: WindowsNetworkBrokerProtocol.Request) {
    val result = CompletableFuture<WindowsNetworkBrokerProtocol.Response>()
    WindowsDirectFlowWorkers.startup.execute {
        try {
            result.complete(pipe.exchangeAllowRejection(request))
        } catch (failure: Throwable) {
            result.completeExceptionally(failure)
        }
    }
    val response = try {
        result.get(5, TimeUnit.SECONDS)
    } catch (failure: InterruptedException) {
        runCatching { (pipe as? WindowsAbortableBrokerPipe)?.abort() }.onFailure(failure::addSuppressed)
        Thread.currentThread().interrupt()
        throw IllegalStateException("Direct broker request was interrupted", failure)
    } catch (failure: ExecutionException) {
        runCatching { (pipe as? WindowsAbortableBrokerPipe)?.abort() }.onFailure(failure::addSuppressed)
        throw IllegalStateException("Direct broker request failed", failure.cause ?: failure)
    } catch (failure: Throwable) {
        runCatching { (pipe as? WindowsAbortableBrokerPipe)?.abort() }.onFailure(failure::addSuppressed)
        throw IllegalStateException("Direct broker request failed", failure)
    }
    verifyDirectResponse(pipe, request, response)
}

private fun verifyDirectResponse(
    pipe: WindowsBrokerPipe,
    request: WindowsNetworkBrokerProtocol.Request,
    response: WindowsNetworkBrokerProtocol.Response,
) {
    if (response.requestId != request.requestId) {
        val failure = IllegalStateException("Direct broker response identity is invalid")
        runCatching { (pipe as? WindowsAbortableBrokerPipe)?.abort() }.onFailure(failure::addSuppressed)
        throw failure
    }
    if (!response.ok) throw DefinitiveWindowsDirectRejection()
}
