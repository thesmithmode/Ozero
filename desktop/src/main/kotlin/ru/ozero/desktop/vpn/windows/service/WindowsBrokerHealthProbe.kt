package ru.ozero.desktop.vpn.windows.service

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** A lease reuses at most one daemon worker for bounded health RPCs. */
internal class WindowsBrokerHealthProbe : AutoCloseable {
    private val worker = ThreadPoolExecutor(
        0, 1, 10, TimeUnit.SECONDS, ArrayBlockingQueue(1),
        { task -> Thread(task, "ozero-windows-lease-health").apply { isDaemon = true } },
    )

    fun exchange(
        pipe: WindowsBrokerPipe,
        request: WindowsNetworkBrokerProtocol.Request.Health,
        timeoutMillis: Long,
    ): WindowsNetworkBrokerProtocol.Response {
        require(timeoutMillis in 1..5_000) { "Windows health timeout is invalid" }
        val result = CompletableFuture<WindowsNetworkBrokerProtocol.Response>()
        worker.execute {
            try {
                result.complete(pipe.exchange(request))
            } catch (failure: Throwable) {
                result.completeExceptionally(failure)
            }
        }
        return try {
            result.get(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (failure: ExecutionException) {
            throw failure.cause ?: failure
        }
    }

    override fun close() {
        worker.shutdown()
    }
}
