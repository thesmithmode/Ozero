package ru.ozero.desktop.vpn.linux

import java.io.EOFException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/** Reads broker frames and reports transport failure to the session owner. */
internal class LinuxHelperBrokerResponseReader(
    private val process: () -> Process?,
    private val ready: CompletableFuture<Unit>,
    private val pending: ConcurrentHashMap<String, CompletableFuture<LinuxHelperBrokerResponse>>,
    private val handleEvent: (JSONObject) -> Unit,
    private val readyReceived: () -> Boolean,
    private val authorizationReceived: () -> Boolean,
    private val isClosed: () -> Boolean,
    private val failBroker: (Throwable) -> Unit,
    private val signalShutdown: () -> Unit,
) {
    fun read() {
        val launched = process() ?: return
        try {
            while (true) {
                val line = readLinuxHelperBoundedLine(launched.inputStream, MAX_FRAME_BYTES)
                val frame = try {
                    parseHelperFrame(line)
                } catch (invalid: Throwable) {
                    throw LinuxHelperBrokerException("Linux helper returned an invalid protocol frame", invalid)
                }
                if (frame.has("event")) handleEvent(frame) else handleLinuxHelperResponse(frame, ready, pending)
            }
        } catch (readFailure: EOFException) {
            val exitCode = if (!readyReceived()) {
                runCatching {
                    if (launched.waitFor(EXIT_STATUS_WAIT_MILLIS, TimeUnit.MILLISECONDS)) launched.exitValue() else null
                }.getOrNull()
            } else {
                null
            }
            handleReadFailure(launched, readFailure, exitCode)
        } catch (readFailure: Throwable) {
            handleReadFailure(launched, readFailure, null)
        }
    }

    private fun handleReadFailure(launched: Process, readFailure: Throwable, exitCode: Int?) {
        val brokerFailure = if (exitCode != null && isLinuxHelperAuthorizationExit(exitCode)) {
            brokerExitFailure(exitCode, readFailure)
        } else {
            readFailure
        }
        if (!isClosed()) {
            failBroker(brokerFailure)
            // The failed client is discarded. A helper still reading stdin would otherwise
            // keep its leases alive indefinitely, blocking the next connection.
            if (readyReceived() && launched.isAlive) signalShutdown()
        }
    }

    fun brokerExitFailure(exitCode: Int, cause: Throwable? = null): LinuxHelperBrokerException {
        val code = if (authorizationReceived()) null else linuxHelperAuthorizationExitCode(exitCode)
        return LinuxHelperBrokerException(
            code?.let { linuxHelperFailureText(it, JSONObject()) }
                ?: "Linux helper session broker exited with status $exitCode",
            cause,
            helperDidNotRun = !readyReceived() && isLinuxHelperAuthorizationExit(exitCode),
            errorCode = code,
        )
    }

    private companion object {
        const val MAX_FRAME_BYTES = 1_048_576
        const val EXIT_STATUS_WAIT_MILLIS = 250L
    }
}
