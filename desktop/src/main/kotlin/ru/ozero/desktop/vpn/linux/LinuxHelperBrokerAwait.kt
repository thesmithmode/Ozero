package ru.ozero.desktop.vpn.linux

import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

internal object LinuxHelperBrokerAwait {
    fun <T> await(future: CompletableFuture<T>, timeoutMillis: Long, action: String): T =
        awaitNanos(future, TimeUnit.MILLISECONDS.toNanos(timeoutMillis), action)

    fun <T> awaitNanos(future: CompletableFuture<T>, timeoutNanos: Long, action: String): T {
        return try {
            future.get(timeoutNanos, TimeUnit.NANOSECONDS)
        } catch (timeout: TimeoutException) {
            throw LinuxHelperBrokerException("$action timed out", timeout)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw LinuxHelperBrokerException("$action was interrupted", interrupted)
        } catch (failed: ExecutionException) {
            throw executionFailure(action, failed)
        }
    }

    private fun executionFailure(action: String, failure: ExecutionException): LinuxHelperBrokerException {
        val cause = failure.cause ?: failure
        return cause as? LinuxHelperBrokerException ?: LinuxHelperBrokerException("$action failed", cause)
    }
}
