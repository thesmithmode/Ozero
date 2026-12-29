package ru.ozero.desktop.vpn.linux

import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.json.JSONObject

/** Sends requests and correlates their responses without owning the broker process. */
internal class LinuxHelperBrokerRequestExchange(
    private val pending: ConcurrentHashMap<String, CompletableFuture<LinuxHelperBrokerResponse>>,
    private val process: () -> Process?,
    private val checkAvailable: () -> Unit,
    private val awaitWrite: (CompletableFuture<Unit>, Long, String) -> Unit,
    private val awaitResponse:
    (CompletableFuture<LinuxHelperBrokerResponse>, Long, String) -> LinuxHelperBrokerResponse,
    private val nanoTime: () -> Long,
    private val isClosed: () -> Boolean,
    private val failBroker: (Throwable) -> Unit,
    private val signalShutdown: () -> Unit,
    private val failure: () -> Throwable?,
    private val recordFailure: (String, Throwable) -> Unit,
) {
    private val writeLock = Any()

    fun request(
        operation: String,
        leaseId: String,
        payload: JSONObject?,
        timeoutMillis: Long,
        beforeWrite: () -> Unit,
    ): JSONObject {
        val requestId = UUID.randomUUID().toString()
        val responseFuture = CompletableFuture<LinuxHelperBrokerResponse>()
        check(pending.putIfAbsent(requestId, responseFuture) == null)
        val requestStartedAtNanos = nanoTime()
        val request = JSONObject()
            .put("requestId", requestId)
            .put("operation", operation)
            .put("leaseId", leaseId)
            .put("payload", payload ?: JSONObject.NULL)
        var requestWriter: Thread? = null
        try {
            val writeFuture = CompletableFuture<Unit>()
            requestWriter = Thread(
                {
                    try {
                        synchronized(writeLock) {
                            checkAvailable()
                            beforeWrite()
                            val output = requireNotNull(process()).outputStream
                            output.write(request.toString().toByteArray(Charsets.UTF_8))
                            output.write('\n'.code)
                            output.flush()
                        }
                        writeFuture.complete(Unit)
                    } catch (writeFailure: Throwable) {
                        writeFuture.completeExceptionally(writeFailure)
                    }
                },
                "ozero-linux-helper-broker-write",
            ).apply {
                isDaemon = true
                start()
            }
            awaitWrite(
                writeFuture,
                minOf(timeoutMillis, MAX_REQUEST_WRITE_TIMEOUT_MILLIS),
                "Linux helper $operation request write",
            )
        } catch (writeFailure: LinuxHelperBrokerException) {
            pending.remove(requestId, responseFuture)
            if (writeFailure.helperDidNotRun) throw writeFailure
            requestWriter?.interrupt()
            throw handleWriteFailure(writeFailure)
        } catch (writeFailure: Throwable) {
            pending.remove(requestId, responseFuture)
            requestWriter?.interrupt()
            throw handleWriteFailure(writeFailure)
        }
        return awaitRequestResponse(operation, requestId, responseFuture, timeoutMillis, requestStartedAtNanos)
    }

    private fun awaitRequestResponse(
        operation: String,
        requestId: String,
        responseFuture: CompletableFuture<LinuxHelperBrokerResponse>,
        timeoutMillis: Long,
        requestStartedAtNanos: Long,
    ): JSONObject = try {
        val remainingNanos = remainingResponseTime(operation, timeoutMillis, requestStartedAtNanos)
        awaitResponse(responseFuture, remainingNanos, "Linux helper $operation").result
    } catch (requestFailure: Throwable) {
        recordFailure("Linux helper $operation failed", requestFailure)
        throw requestFailure
    } finally {
        pending.remove(requestId, responseFuture)
    }

    private fun handleWriteFailure(writeFailure: Throwable): Throwable {
        val brokerFailure = if (writeFailure is LinuxHelperBrokerException && writeFailure.cause is TimeoutException) {
            writeFailure
        } else {
            LinuxHelperBrokerException("Could not write to the Linux helper session broker", writeFailure)
        }
        if (!isClosed()) {
            failBroker(brokerFailure)
            signalShutdown()
        }
        // A response can fail validation before flush returns. Closing the failed
        // helper's stdin must not replace the first protocol error with a write error.
        return failure() as? LinuxHelperBrokerException ?: brokerFailure
    }

    private fun remainingResponseTime(operation: String, timeoutMillis: Long, startedAtNanos: Long): Long {
        val remainingNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMillis) - (nanoTime() - startedAtNanos)
        if (remainingNanos <= 0L) {
            throw LinuxHelperBrokerException(
                "Linux helper $operation timed out",
                TimeoutException("Linux helper $operation timed out"),
            )
        }
        return remainingNanos
    }

    private companion object {
        const val MAX_REQUEST_WRITE_TIMEOUT_MILLIS = 5_000L
    }
}
