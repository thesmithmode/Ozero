package ru.ozero.desktop.vpn.windows.service

import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

/** Owns the protected classifier runtime over the same authenticated pipe as its network lease. */
internal class WindowsBrokerClassifierLease(
    internal val id: UUID,
    private var connection: WindowsBrokerPipe,
    private val acquire: () -> WindowsBrokerPipe,
    private val reconnect: () -> WindowsBrokerPipe,
    private val routeInUse: () -> Boolean,
    private val onClosed: (WindowsBrokerClassifierLease) -> Unit,
    programData: Path,
) : AutoCloseable {
    val executable: Path = programData.toAbsolutePath().normalize()
        .resolve("Ozero").resolve("ClassifierRuntime").resolve(id.toString()).resolve("sing-box.exe")
    private var closing = false
    private var closed = false
    private var stopUnknown = false
    private var closeInProgress = false

    @Synchronized
    fun borrow(): WindowsBrokerPipe {
        check(!closing && !closed && !stopUnknown) { "Classifier lease is not available" }
        return acquire()
    }

    internal fun reconnectAfterAbort(): WindowsBrokerPipe = reconnect()

    fun prepare() {
        exchange(WindowsNetworkBrokerProtocol.Request.PrepareClassifier(UUID.randomUUID(), id))
        await(WindowsDirectClassifierState.READY)
    }

    fun register(pid: Long) {
        require(pid in 1..Int.MAX_VALUE.toLong()) { "Invalid classifier process identity" }
        exchange(WindowsNetworkBrokerProtocol.Request.RegisterClassifier(UUID.randomUUID(), id, pid.toInt()))
        await(WindowsDirectClassifierState.REGISTERED)
    }

    private fun await(expected: WindowsDirectClassifierState) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(STAGING_TIMEOUT_SECONDS)
        while (System.nanoTime() < deadline) {
            val response = exchange(WindowsNetworkBrokerProtocol.Request.ClassifierState(UUID.randomUUID(), id))
            val state = WindowsDirectClassifierState.entries.singleOrNull { it.wireCode == response.processExitCode }
                ?: throw IllegalStateException("Classifier service state is invalid")
            if (state == expected) return
            check(state != WindowsDirectClassifierState.FAILED) { "Classifier service preparation failed" }
            val pending = state == WindowsDirectClassifierState.PREPARING ||
                state == WindowsDirectClassifierState.REGISTERING
            check(pending) {
                "Classifier service state changed unexpectedly"
            }
            Thread.sleep(POLL_MILLIS)
        }
        throw IllegalStateException("Classifier service preparation timed out")
    }

    private fun exchange(
        request: WindowsNetworkBrokerProtocol.Request,
        duringClose: Boolean = false,
    ): WindowsNetworkBrokerProtocol.Response {
        val pipe = synchronized(this) {
            check((!closing || duringClose) && !closed && !stopUnknown) { "Classifier lease is not available" }
            connection
        }
        val result = CompletableFuture<WindowsNetworkBrokerProtocol.Response>()
        Thread({
            try {
                result.complete(pipe.exchange(request))
            } catch (failure: Throwable) {
                result.completeExceptionally(failure)
            }
        }, "ozero-windows-classifier-rpc").apply {
            isDaemon = true
            start()
        }
        try {
            val response = result.get(RPC_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            check(response.ok && response.requestId == request.requestId) { "Classifier service request was rejected" }
            return response
        } catch (failure: InterruptedException) {
            retire(pipe, failure)
            Thread.currentThread().interrupt()
            throw IllegalStateException("Classifier service request failed", failure)
        } catch (failure: ExecutionException) {
            retire(pipe, failure)
            throw IllegalStateException("Classifier service request failed", failure.cause ?: failure)
        } catch (failure: Throwable) {
            retire(pipe, failure)
            throw IllegalStateException("Classifier service request failed", failure)
        }
    }

    private fun retire(pipe: WindowsBrokerPipe, failure: Throwable) {
        synchronized(this) { stopUnknown = true }
        runCatching { (pipe as? WindowsAbortableBrokerPipe)?.abort() }.onFailure(failure::addSuppressed)
    }

    override fun close() {
        synchronized(this) {
            if (closed) return
            check(!routeInUse()) { "Stop dependent Windows routes before the classifier" }
            check(!closeInProgress) { "Classifier cleanup is already in progress" }
            closing = true
            closeInProgress = true
        }
        try {
            synchronized(this) {
                if (stopUnknown) {
                    connection.close()
                    connection = reconnect()
                    stopUnknown = false
                }
            }
            // The caller has already stopped its child; the service refuses an active classifier.
            exchange(WindowsNetworkBrokerProtocol.Request.StopClassifier(UUID.randomUUID(), id), duringClose = true)
            connection.close()
            synchronized(this) {
                closed = true
                closeInProgress = false
            }
            onClosed(this)
        } catch (failure: Throwable) {
            synchronized(this) {
                stopUnknown = true
                closeInProgress = false
            }
            runCatching { (connection as? WindowsAbortableBrokerPipe)?.abort() }.onFailure(failure::addSuppressed)
            throw failure
        }
    }

    private companion object {
        const val RPC_TIMEOUT_SECONDS = 5L
        const val STAGING_TIMEOUT_SECONDS = 30L
        const val POLL_MILLIS = 50L
    }
}
