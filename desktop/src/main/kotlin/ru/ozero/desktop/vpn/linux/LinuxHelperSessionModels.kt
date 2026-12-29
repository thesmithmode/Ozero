package ru.ozero.desktop.vpn.linux

import java.io.IOException
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean

// Keep helper response reading independent of callbacks that may stop another lease.
internal fun observeLinuxHelperExit(
    exitSignal: CompletableFuture<Int>,
    action: (Int?, Throwable?) -> Unit,
) {
    if (exitSignal.isDone) {
        exitSignal.whenComplete { code, failure -> action(code, failure) }
    } else {
        exitSignal.whenCompleteAsync { code, failure -> action(code, failure) }
    }
}

internal data class LinuxHelperReady(
    val ready: String? = null,
    val pid: Long? = null,
    val port: Int? = null,
    val token: ByteArray? = null,
) {
    val isPlainReady: Boolean
        get() = ready == "READY" && pid == null && port == null && token == null

    override fun toString(): String {
        val tokenState = if (token == null) "null" else "[redacted]"
        return "LinuxHelperReady(ready=$ready, pid=$pid, port=$port, token=$tokenState)"
    }
}

internal object LinuxHelperRelayToken {
    const val ENCODED_SIZE = 43
    const val SIZE = 32

    fun decodeAndClear(encoded: ByteArray): ByteArray? {
        try {
            if (encoded.size != ENCODED_SIZE) return null
            val token = Base64.getUrlDecoder().decode(encoded)
            val canonical = Base64.getUrlEncoder().withoutPadding().encode(token)
            val valid = token.size == SIZE && canonical.contentEquals(encoded)
            canonical.fill(0)
            if (valid) return token
            token.fill(0)
            return null
        } catch (_: IllegalArgumentException) {
            return null
        } finally {
            encoded.fill(0)
        }
    }
}

internal class LinuxHelperSessionLease internal constructor(
    val leaseId: String,
    val ready: LinuxHelperReady,
    val exitSignal: CompletableFuture<Int>,
    private val stopAction: (Long) -> Unit,
) : AutoCloseable {
    private val stopped = AtomicBoolean(false)

    fun stop(timeoutMillis: Long = DEFAULT_STOP_TIMEOUT_MILLIS) {
        if (stopped.get()) return
        stopAction(timeoutMillis)
        stopped.set(true)
    }

    override fun close() = stop()

    private companion object {
        const val DEFAULT_STOP_TIMEOUT_MILLIS = 60_000L
    }
}

internal class LinuxHelperBrokerException(
    message: String,
    cause: Throwable? = null,
    val helperDidNotRun: Boolean = false,
    val discardBroker: Boolean = helperDidNotRun,
    val missingDependency: LinuxHelperDependency? = null,
    val errorCode: String? = null,
    val conflictInterface: String? = null,
    val conflictOwner: String? = null,
    val handoverManager: String? = null,
    val residualRule: LinuxResidualRoutingRule? = null,
) : IOException(message, cause) {
    fun withNoLease(action: String): LinuxHelperBrokerException =
        if (helperDidNotRun) {
            this
        } else {
            LinuxHelperBrokerException(
                "${message ?: "$action failed"}; no lease was created",
                this,
                helperDidNotRun = true,
            )
        }
}
