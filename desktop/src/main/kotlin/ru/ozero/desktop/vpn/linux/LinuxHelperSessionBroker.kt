package ru.ozero.desktop.vpn.linux

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import ru.ozero.desktop.settings.DesktopLogStore

internal fun cancelledBeforeAuthorization() = LinuxHelperBrokerException(
    "Linux helper start was cancelled before authorization; no lease was created",
    CancellationException("Linux helper start was cancelled"),
    helperDidNotRun = true,
    discardBroker = false,
)

internal fun checkStartCancellation(cancelRequested: AtomicBoolean?) {
    if (cancelRequested?.get() == true) throw cancelledBeforeAuthorization()
}

internal class LinuxHelperSessionBrokerClient(
    private val launchBroker: () -> Process,
    private val expectedUid: () -> Long = { currentLinuxUid() },
    private val authorizationTimeoutMillis: Long = 120_000,
    private val startupTimeoutMillis: Long = 15_000,
    private val defaultRequestTimeoutMillis: Long = 120_000,
    private val shutdownTimeoutMillis: Long = 60_000,
    private val diagnosticLogger: (String, Throwable) -> Unit = { _, _ -> },
    private val engineLogLogger: (DesktopLogStore.Level, String, String) -> Unit = { _, _, _ -> },
    private val recoverOrphanedLease: ((String, Long) -> Unit)? = null,
    private val onLeaseStopped: ((String) -> Unit)? = null,
    private val onLeaseYielded: ((String) -> Unit)? = null,
    private val requestNanoTime: () -> Long = System::nanoTime,
    private val onBrokerFailure: ((Boolean) -> Unit)? = null,
) : AutoCloseable {
    private class LeaseState(val mode: String) {
        val exitSignal = CompletableFuture<Int>()
        var stopFuture: CompletableFuture<Unit>? = null
        var stopped = false
        var startPending = true
        var startRequestSent = false
        var classifierQuiesceRequested = false
        val cancelledBeforeRequest = CompletableFuture<Unit>()
        var cancellationFailure: LinuxHelperBrokerException? = null
    }

    private data class Response(val requestId: String, val result: JSONObject)

    private data class PendingStartCancellation(
        val accepted: Boolean = false,
        val leasesToStop: List<String> = emptyList(),
        val startupFailure: LinuxHelperBrokerException? = null,
    )

    private val stateLock = Any()
    private val writeLock = Any()
    private val processLock = Any()
    private val pending = ConcurrentHashMap<String, CompletableFuture<Response>>()
    private val leases = ConcurrentHashMap<String, LeaseState>()
    private val yieldingLeases = ConcurrentHashMap.newKeySet<String>()

    fun markYieldForActiveLeases() {
        synchronized(stateLock) {
            leases.forEach { (id, state) ->
                if (!state.startPending && !state.stopped && yieldingLeases.add(id)) {
                    onLeaseYielded?.invoke(id)
                }
            }
        }
    }

    private val authorizationReady = CompletableFuture<Unit>()
    private val ready = CompletableFuture<Unit>()
    private val closed = AtomicBoolean(false)
    private val unreadyTerminationStarted = AtomicBoolean(false)
    private val shutdownSignalStarted = AtomicBoolean(false)
    private val failure = AtomicReference<Throwable?>()
    private val loggedFailures = ConcurrentHashMap.newKeySet<Throwable>()

    @Volatile
    private var process: Process? = null
    private var launchAttempted = false
    private val launchFinished = CompletableFuture<Unit>()

    @Volatile
    private var cleanupCompleted = false

    private var closeCompleted = false

    @Volatile
    private var authorizationReceived = false

    @Volatile
    private var readyReceived = false

    init {
        require(
            authorizationTimeoutMillis > 0 &&
                startupTimeoutMillis > 0 &&
                defaultRequestTimeoutMillis > 0 &&
                shutdownTimeoutMillis > 0,
        )
    }

    fun karingPreflight(identity: Boolean = false): JSONObject = request(
        if (identity) "karing-identity" else "karing-preflight",
        UUID.randomUUID().toString(), null, defaultRequestTimeoutMillis,
    )

    fun inspectPolicyDns(leaseId: String, timeoutMillis: Long): JSONObject {
        validateLinuxHelperLeaseId(leaseId)
        val owned = synchronized(stateLock) {
            checkAvailable()
            val state = checkNotNull(leases[leaseId])
            check(state.mode == "singbox-tun" && !state.startPending && !state.stopped && state.stopFuture == null)
            state
        }
        return request("inspect-policy-dns", leaseId, null, timeoutMillis, owned)
    }

    fun start(
        leaseId: String,
        payload: JSONObject,
        timeoutMillis: Long = defaultRequestTimeoutMillis,
        onCleanupFailed: (String) -> Unit = {},
    ): LinuxHelperSessionLease = startCancellable(leaseId, payload, timeoutMillis, null, onCleanupFailed)

    fun startCancellable(
        leaseId: String,
        payload: JSONObject,
        timeoutMillis: Long,
        cancelRequested: AtomicBoolean?,
        onCleanupFailed: (String) -> Unit,
    ): LinuxHelperSessionLease {
        validateLinuxHelperLeaseId(leaseId)
        require(timeoutMillis > 0)
        val leaseState = LeaseState(payload.optString("mode"))
        synchronized(stateLock) {
            // A cancellation before registration sees no lease. Later cancellations use the
            // same lock in markPendingStartsCancelled and will see the registered start.
            checkStartCancellation(cancelRequested)
            checkAvailable()
            require(leases.putIfAbsent(leaseId, leaseState) == null) { "Linux helper lease is already registered" }
        }

        // Keep preparation cancellable, but never start a helper to roll back an unsent payload.
        val prepared = runCatching { JSONObject(payload.toString()) }.onFailure {
            if (leases.remove(leaseId, leaseState)) notifyLeaseStopped(leaseId)
        }.getOrThrow()
        try {
            val result = request("start", leaseId, prepared, timeoutMillis, leaseState)
            val metadata = parseReady(result)
            synchronized(stateLock) { leaseState.startPending = false }
            if (leaseState.exitSignal.isDone) {
                throw LinuxHelperBrokerException("Linux helper lease exited during startup")
            }
            return LinuxHelperSessionLease(
                leaseId = leaseId,
                ready = metadata,
                exitSignal = leaseState.exitSignal,
                stopAction = { stop(leaseId, it) },
            )
        } catch (startFailure: Throwable) {
            var cleanupFailed = false
            if (startFailure !is LinuxHelperBrokerException || !startFailure.helperDidNotRun) {
                runCatching { stop(leaseId, CLEANUP_TIMEOUT_MILLIS) }
                    .onFailure {
                        cleanupFailed = true
                        if (it !== startFailure) startFailure.addSuppressed(it)
                    }
            }
            if (cleanupFailed) {
                // start() cannot return a lease on failure. Preserve a retry path for its owner.
                runCatching { onCleanupFailed(leaseId) }.onFailure {
                    if (it !== startFailure) startFailure.addSuppressed(it)
                }
            } else {
                leases.remove(leaseId, leaseState)
            }
            synchronized(stateLock) {
                if (!leaseState.stopped && !cleanupFailed) leaseState.exitSignal.completeExceptionally(startFailure)
            }
            throw startFailure
        }
    }

    /** Re-arm the same owned classifier lease without releasing its protection on a failed attempt. */
    fun restartClassifier(leaseId: String, timeoutMillis: Long): LinuxHelperSessionLease {
        validateLinuxHelperLeaseId(leaseId)
        require(timeoutMillis > 0)
        val replacement = synchronized(stateLock) {
            checkAvailable()
            val previous = checkNotNull(leases[leaseId])
            require(
                previous.mode == "singbox-run" &&
                    previous.exitSignal.isDone &&
                    !previous.classifierQuiesceRequested &&
                    !previous.stopped &&
                    !previous.startPending &&
                    previous.stopFuture == null
            ) {
                "Only an exited owned Linux classifier can be restarted"
            }
            LeaseState(previous.mode).also { leases[leaseId] = it }
        }
        try {
            val metadata = parseReady(request("restart-singbox", leaseId, null, timeoutMillis, replacement))
            synchronized(stateLock) { replacement.startPending = false }
            check(!replacement.exitSignal.isDone) { "The recovered classifier exited during startup" }
            return LinuxHelperSessionLease(leaseId, metadata, replacement.exitSignal) { stop(leaseId, it) }
        } catch (restartFailure: Throwable) {
            synchronized(stateLock) { replacement.startPending = false }
            // Never call Stop to roll back a failed restart. The exact same helper
            // still owns the classifier slot and protected route/device leases.
            replacement.exitSignal.completeExceptionally(restartFailure)
            throw restartFailure
        }
    }

    /** Terminally stop the exact owned classifier while retaining its route and device leases. */
    fun quiesceClassifier(leaseId: String, timeoutMillis: Long) {
        validateLinuxHelperLeaseId(leaseId)
        require(timeoutMillis > 0)
        val owned = synchronized(stateLock) {
            checkAvailable()
            val previous = leases[leaseId] ?: error("The owned Linux classifier is unavailable")
            val ownedClassifier = previous.mode == "singbox-run" && !previous.stopped
            val settled = !previous.startPending && previous.stopFuture == null
            require(ownedClassifier && settled) { "Only the owned Linux policy classifier can be quiesced" }
            // Even a lost response must not permit restarting a dead target's
            // classifier. Explicit Stop still owns complete cleanup.
            previous.classifierQuiesceRequested = true
            previous
        }
        val reply = request("quiesce-singbox", leaseId, null, timeoutMillis, owned)
        val code = reply.opt("exitCode")
        require(reply.length() == 1 && code is Int && code in -255..255) {
            "The classifier exit response is invalid"
        }
        if (!owned.exitSignal.complete(code) && !owned.exitSignal.isCompletedExceptionally) {
            // A failed restart may have completed the signal without a real
            // exit status. The exact retained lease reply establishes that
            // status now; only a previous confirmed status can contradict it.
            require(owned.exitSignal.getNow(null) == code) { "The classifier exit identity changed" }
        }
    }

    fun stop(leaseId: String, timeoutMillis: Long = defaultRequestTimeoutMillis) {
        validateLinuxHelperLeaseId(leaseId)
        require(timeoutMillis > 0)
        val stopState = synchronized(stateLock) {
            val leaseState = leases[leaseId] ?: return@synchronized null
            if (leaseState.stopped) return
            val existing = leaseState.stopFuture
            if (existing != null) return@synchronized Triple(leaseState, existing, false)
            val created = CompletableFuture<Unit>()
            leaseState.stopFuture = created
            Triple(leaseState, created, true)
        }
        if (stopState == null) {
            failure.get()?.let { brokerFailure ->
                // Authorization/startup failures before READY cannot have created this lease.
                // Do not launch a replacement privileged helper just to stop a nonexistent lease.
                if ((brokerFailure as? LinuxHelperBrokerException)?.helperDidNotRun != true) {
                    recoverOrphanedLease?.invoke(leaseId, timeoutMillis) ?: throw brokerFailure
                }
            }
            return
        }
        val (leaseState, stopFuture, owner) = stopState
        if (!owner) {
            await(stopFuture, timeoutMillis, "Linux helper lease stop")
            return
        }

        try {
            val yieldPayload = if (leaseId in yieldingLeases) JSONObject().put("yieldToOtherVpn", true) else null
            request("stop", leaseId, yieldPayload, timeoutMillis)
            completeLeaseStop(leaseId, leaseState, stopFuture)
        } catch (stopFailure: Throwable) {
            if (recoverAfterStopFailure(leaseId, timeoutMillis, leaseState, stopFuture, stopFailure)) return
            synchronized(stateLock) {
                if (leaseState.stopFuture === stopFuture) leaseState.stopFuture = null
            }
            stopFuture.completeExceptionally(stopFailure)
            throw stopFailure
        }
    }

    private fun recoverAfterStopFailure(
        leaseId: String,
        timeoutMillis: Long,
        leaseState: LeaseState,
        stopFuture: CompletableFuture<Unit>,
        stopFailure: Throwable,
    ): Boolean {
        val recovery = recoverOrphanedLease
        if (failure.get() == null || recovery == null) return false
        return try {
            recovery(leaseId, timeoutMillis)
            completeLeaseStop(leaseId, leaseState, stopFuture)
            true
        } catch (recoveryFailure: Throwable) {
            if (recoveryFailure !== stopFailure) stopFailure.addSuppressed(recoveryFailure)
            false
        }
    }

    private fun completeLeaseStop(leaseId: String, leaseState: LeaseState, stopFuture: CompletableFuture<Unit>) {
        synchronized(stateLock) {
            leaseState.stopped = true
            yieldingLeases.remove(leaseId)
            // A failed broker cannot accept new leases. Keep the stopped state so a racing
            // caller cannot start another privileged recovery for this lease.
            if (failure.get() == null) leases.remove(leaseId, leaseState)
        }
        notifyLeaseStopped(leaseId)
        stopFuture.complete(Unit)
        // Completion can synchronously close another lease. Never run callbacks under stateLock.
        leaseState.exitSignal.complete(0)
    }

    private fun notifyLeaseStopped(leaseId: String) {
        runCatching { onLeaseStopped?.invoke(leaseId) }
    }

    internal fun stopOrphanedLease(
        leaseId: String,
        timeoutMillis: Long = defaultRequestTimeoutMillis,
        yieldToOtherVpn: Boolean = false,
    ) {
        validateLinuxHelperLeaseId(leaseId)
        val payload = if (yieldToOtherVpn) JSONObject().put("yieldToOtherVpn", true) else null
        request("stop", leaseId, payload, timeoutMillis)
    }

    fun cancelPendingStarts(modes: Set<String>, timeoutMillis: Long = defaultRequestTimeoutMillis): Boolean {
        val cancellation = markPendingStartsCancelled(modes, timeoutMillis)
        if (!cancellation.accepted) return false
        finishPendingStartCancellation(cancellation, timeoutMillis)
        return true
    }

    fun cancelPendingStartsAsync(modes: Set<String>, timeoutMillis: Long = defaultRequestTimeoutMillis): Boolean {
        val cancellation = markPendingStartsCancelled(modes, timeoutMillis)
        if (!cancellation.accepted) return false
        if (cancellation.startupFailure == null && cancellation.leasesToStop.isEmpty()) return true
        Thread(
            { finishPendingStartCancellation(cancellation, timeoutMillis) },
            "ozero-linux-helper-broker-cancel",
        ).apply {
            isDaemon = true
            start()
        }
        return true
    }

    private fun markPendingStartsCancelled(modes: Set<String>, timeoutMillis: Long): PendingStartCancellation {
        require(modes.isNotEmpty())
        require(timeoutMillis > 0)
        var signalsToComplete: List<LeaseState> = emptyList()
        val cancellation = synchronized(stateLock) {
            val candidates = leases.entries.filter { (_, state) ->
                state.startPending && state.mode in modes && !state.stopped && state.cancellationFailure == null
            }
            if (candidates.isEmpty()) return PendingStartCancellation()

            val cancelledBeforeRequest = mutableListOf<LeaseState>()
            val leasesToStop = mutableListOf<String>()
            candidates.forEach { (leaseId, state) ->
                if (state.startRequestSent) {
                    leasesToStop += leaseId
                } else {
                    state.cancellationFailure = cancelledBeforeAuthorization()
                    cancelledBeforeRequest += state
                }
            }

            val anotherUncancelledStartIsWaiting = leases.values.any { state ->
                state.startPending && !state.startRequestSent && !state.stopped && state.cancellationFailure == null
            }
            val shouldAbortStartup =
                !readyReceived &&
                    cancelledBeforeRequest.isNotEmpty() &&
                    !anotherUncancelledStartIsWaiting
            val startupFailure = if (shouldAbortStartup) {
                val original = requireNotNull(cancelledBeforeRequest.first().cancellationFailure)
                LinuxHelperBrokerException(
                    original.message ?: "Linux helper start was cancelled before authorization",
                    original.cause,
                    helperDidNotRun = true,
                    discardBroker = true,
                ).also { failure -> cancelledBeforeRequest.forEach { it.cancellationFailure = failure } }
            } else {
                null
            }
            val claimedStartupFailure = startupFailure?.takeIf { failure.compareAndSet(null, it) }
            if (claimedStartupFailure == null) signalsToComplete = cancelledBeforeRequest
            PendingStartCancellation(
                accepted = true,
                leasesToStop = leasesToStop,
                startupFailure = claimedStartupFailure,
            )
        }
        signalsToComplete.forEach { state ->
            state.cancellationFailure?.let { state.cancelledBeforeRequest.completeExceptionally(it) }
        }
        return cancellation
    }

    private fun finishPendingStartCancellation(cancellation: PendingStartCancellation, timeoutMillis: Long) {
        cancellation.startupFailure?.let { startupFailure ->
            try {
                terminateUnreadyBroker()
            } finally {
                completeBrokerFailure(startupFailure, recordDiagnostic = false)
            }
        }
        cancellation.leasesToStop.forEach { leaseId -> runCatching { stop(leaseId, timeoutMillis) } }
    }

    private fun request(
        operation: String,
        leaseId: String,
        payload: JSONObject?,
        timeoutMillis: Long,
        leaseState: LeaseState? = null,
    ): JSONObject {
        require(
            operation in setOf(
                "start", "stop", "karing-preflight", "karing-identity", "restart-singbox", "quiesce-singbox",
                "inspect-policy-dns",
            ),
        )
        require(timeoutMillis > 0)
        ensureReady(leaseState)
        checkAvailable()
        val requestId = UUID.randomUUID().toString()
        val responseFuture = CompletableFuture<Response>()
        check(pending.putIfAbsent(requestId, responseFuture) == null)
        val requestStartedAtNanos = requestNanoTime()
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
                            val cancellationBeforeWrite = synchronized(stateLock) {
                                leaseState?.cancellationFailure.also { cancellation ->
                                    val startsLease = operation == "start" || operation == "restart-singbox"
                                    if (cancellation == null && leaseState != null && startsLease) {
                                        leaseState.startRequestSent = true
                                    }
                                }
                            }
                            if (cancellationBeforeWrite != null) throw cancellationBeforeWrite
                            val output = requireNotNull(process).outputStream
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
            await(
                writeFuture,
                minOf(timeoutMillis, MAX_REQUEST_WRITE_TIMEOUT_MILLIS),
                "Linux helper $operation request write",
            )
        } catch (writeFailure: Throwable) {
            pending.remove(requestId, responseFuture)
            if (writeFailure is LinuxHelperBrokerException && writeFailure.helperDidNotRun) throw writeFailure
            requestWriter?.interrupt()
            val timedOut = writeFailure is LinuxHelperBrokerException &&
                writeFailure.cause is TimeoutException
            val brokerFailure = if (timedOut) {
                writeFailure
            } else {
                LinuxHelperBrokerException("Could not write to the Linux helper session broker", writeFailure)
            }
            if (!closed.get()) {
                failBroker(brokerFailure)
                signalBrokerShutdown()
            }
            // A response can fail validation before flush returns. Closing the failed
            // helper's stdin must not replace the first protocol error with a write error.
            throw (failure.get() as? LinuxHelperBrokerException ?: brokerFailure)
        }
        return try {
            val remainingNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMillis) -
                (requestNanoTime() - requestStartedAtNanos)
            if (remainingNanos <= 0L) {
                throw LinuxHelperBrokerException(
                    "Linux helper $operation timed out",
                    TimeoutException("Linux helper $operation timed out"),
                )
            }
            awaitNanos(responseFuture, remainingNanos, "Linux helper $operation").result
        } catch (requestFailure: Throwable) {
            recordFailure("Linux helper $operation failed", requestFailure)
            throw requestFailure
        } finally {
            pending.remove(requestId, responseFuture)
        }
    }

    private fun ensureReady(leaseState: LeaseState? = null) {
        synchronized(processLock) {
            if (!launchAttempted) {
                synchronized(stateLock) {
                    // A different start may still be preparing its payload. Let that owner
                    // request authorization only once it is ready to send its own request.
                    checkStartupCancellation(leaseState)
                    checkAvailable()
                    launchAttempted = true
                }
                val launched = launchProcess()
                Thread(::readResponses, "ozero-linux-helper-broker-output").apply {
                    isDaemon = true
                    start()
                }
                Thread({ drainDiagnostics(launched.errorStream) }, "ozero-linux-helper-broker-error").apply {
                    isDaemon = true
                    start()
                }
                launched.onExit().thenAccept { exited ->
                    if (!closed.get()) failBroker(brokerExitFailure(exited.exitValue()))
                }
            }
        }
        awaitStartupStage(leaseState, authorizationReady, authorizationTimeoutMillis, "Linux helper authorization") {
            authorizationReceived
        }
        // The readiness future also reports a transport failure between authorized and ready.
        awaitStartupStage(leaseState, ready, startupTimeoutMillis, "Linux helper session broker readiness") {
            readyReceived
        }
        checkAvailable()
    }

    private fun launchProcess(): Process {
        val launched = try {
            launchBroker()
        } catch (launchFailure: Throwable) {
            val brokerFailure = launchFailure as? LinuxHelperBrokerException ?: LinuxHelperBrokerException(
                "Could not launch the Linux privilege session broker",
                launchFailure,
                helperDidNotRun = true,
            )
            try {
                failBroker(brokerFailure)
            } finally {
                launchFinished.complete(Unit)
            }
            throw brokerFailure
        }
        process = launched
        launchFinished.complete(Unit)
        if (closed.get()) {
            terminateUnreadyBroker()
            // No request can be written before ensureReady returns.
            throw LinuxHelperBrokerException(
                "Linux helper session broker is closed",
                helperDidNotRun = true,
            )
        }
        if (failure.get() != null) {
            terminateUnreadyBroker()
            checkAvailable()
        }
        return launched
    }

    private fun awaitStartupStage(
        leaseState: LeaseState?,
        signal: CompletableFuture<Unit>,
        timeoutMillis: Long,
        action: String,
        received: () -> Boolean,
    ) {
        try {
            val completion = if (leaseState == null) {
                signal
            } else {
                CompletableFuture.anyOf(signal, leaseState.cancelledBeforeRequest).thenApply { Unit }
            }
            await(completion, timeoutMillis, action)
        } catch (stageFailure: LinuxHelperBrokerException) {
            checkStartupCancellation(leaseState)
            if (received()) throw stageFailure
            val noLeaseFailure = if (stageFailure.helperDidNotRun) {
                stageFailure
            } else {
                LinuxHelperBrokerException(
                    "${stageFailure.message ?: "$action failed"}; no lease was created",
                    stageFailure,
                    helperDidNotRun = true,
                )
            }
            failBroker(noLeaseFailure)
            terminateUnreadyBroker()
            throw noLeaseFailure
        }
        checkStartupCancellation(leaseState)
    }

    private fun checkStartupCancellation(leaseState: LeaseState?) {
        synchronized(stateLock) { leaseState?.cancellationFailure }?.let { throw it }
    }

    private fun terminateUnreadyBroker() {
        val launched = process ?: return
        if (!unreadyTerminationStarted.compareAndSet(false, true)) return
        runCatching { launched.destroy() }
        signalBrokerShutdown()
        val interrupted = try {
            if (launched.waitFor(STARTUP_TERMINATION_GRACE_MILLIS, TimeUnit.MILLISECONDS)) return
            false
        } catch (_: InterruptedException) {
            true
        }
        try {
            forceUnreadyBrokerExit(launched)
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private fun forceUnreadyBrokerExit(launched: Process) {
        val exited = try {
            launched.destroyForcibly()
            launched.waitFor(STARTUP_TERMINATION_GRACE_MILLIS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } catch (_: RuntimeException) {
            false
        }
        if (!exited) {
            recordFailure(
                "Linux helper authorization process exit could not be confirmed",
                LinuxHelperBrokerException("Linux helper authorization process exit could not be confirmed"),
            )
        }
    }

    private fun signalBrokerShutdown() {
        val launched = process ?: return
        if (!shutdownSignalStarted.compareAndSet(false, true)) return
        Thread(
            {
                if (closeBrokerInput(launched)) awaitSignaledBroker(launched)
            },
            "ozero-linux-helper-broker-failed-shutdown",
        ).apply {
            isDaemon = true
            start()
        }
    }

    private fun closeBrokerInput(launched: Process): Boolean {
        return try {
            // EOF lets the privileged helper clean up without killing its authorization agent.
            // A blocked writer may hold the stream lock, so this runs on the signal thread.
            launched.outputStream.close()
            true
        } catch (failure: Throwable) {
            shutdownSignalStarted.set(false)
            recordFailure("Linux helper could not be signaled", failure)
            false
        }
    }

    private fun awaitSignaledBroker(launched: Process) {
        try {
            if (!launched.waitFor(shutdownTimeoutMillis, TimeUnit.MILLISECONDS)) {
                recordFailure(
                    "Linux helper cleanup did not finish after closing broker input",
                    LinuxHelperBrokerException("Linux helper cleanup is still running"),
                )
            }
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            recordFailure(
                "Linux helper cleanup was interrupted after closing broker input",
                LinuxHelperBrokerException("Linux helper cleanup was interrupted", interrupted),
            )
        } catch (failure: Throwable) {
            recordFailure("Linux helper cleanup could not be observed", failure)
        }
    }

    private fun readResponses() {
        val launched = process ?: return
        try {
            while (true) {
                val line = readBoundedLine(launched.inputStream, MAX_FRAME_BYTES)
                val frame = try {
                    parseHelperFrame(line)
                } catch (invalid: Throwable) {
                    throw LinuxHelperBrokerException("Linux helper returned an invalid protocol frame", invalid)
                }
                if (frame.has("event")) handleEvent(frame) else handleResponse(frame)
            }
        } catch (readFailure: Throwable) {
            val exitCode = if (!readyReceived && readFailure is EOFException) {
                runCatching {
                    if (launched.waitFor(EXIT_STATUS_WAIT_MILLIS, TimeUnit.MILLISECONDS)) launched.exitValue() else null
                }.getOrNull()
            } else {
                null
            }
            val brokerFailure = if (exitCode != null && isAuthorizationExit(exitCode)) {
                brokerExitFailure(exitCode, readFailure)
            } else {
                readFailure
            }
            if (!closed.get()) {
                failBroker(brokerFailure)
                // The failed client is discarded. A helper still reading stdin would otherwise
                // keep its leases alive indefinitely, blocking the next connection.
                if (readyReceived && launched.isAlive) signalBrokerShutdown()
            }
        }
    }

    private fun handleEvent(frame: JSONObject) {
        when (frame.optString("event")) {
            "authorized" -> synchronized(stateLock) {
                validateIdentityEvent(frame, "authorized", "authorization")
                if (authorizationReceived || readyReceived) {
                    throw LinuxHelperBrokerException("Linux helper returned invalid authorization metadata")
                }
                authorizationReceived = true
                authorizationReady.complete(Unit)
            }
            "ready" -> synchronized(stateLock) {
                checkAvailable()
                validateIdentityEvent(frame, "ready", "readiness")
                if (!authorizationReceived || readyReceived) {
                    throw LinuxHelperBrokerException("Linux helper returned invalid readiness metadata")
                }
                readyReceived = true
                ready.complete(Unit)
            }
            "exit" -> {
                if (!ready.isDone) throw LinuxHelperBrokerException("Linux helper sent an exit event before readiness")
                if (!hasExactFields(frame, setOf("event", "leaseId", "exitCode"))) {
                    throw LinuxHelperBrokerException("Linux helper returned invalid lease exit metadata")
                }
                val leaseId = frame.optString("leaseId")
                val rawExitCode = frame.opt("exitCode")
                if (!isLeaseId(leaseId) || rawExitCode !is Int || rawExitCode !in -255..255) {
                    throw LinuxHelperBrokerException("Linux helper returned invalid lease exit metadata")
                }
                leases[leaseId]?.exitSignal?.complete(rawExitCode)
            }
            else -> throw LinuxHelperBrokerException("Linux helper returned an unknown protocol event")
        }
    }

    private fun validateIdentityEvent(frame: JSONObject, eventName: String, metadataName: String) {
        val uid = frame.integer("uid")
        val expectedEvent = hasExactFields(frame, setOf("event", "version", "uid")) &&
            frame.opt("event") == eventName
        if (!expectedEvent || frame.opt("version") != PROTOCOL_VERSION || uid == null) {
            throw LinuxHelperBrokerException("Linux helper returned invalid $metadataName metadata")
        }
        val expected = try {
            expectedUid()
        } catch (uidFailure: Throwable) {
            throw LinuxHelperBrokerException("Could not verify the Linux helper caller identity", uidFailure)
        }
        if (uid != expected) {
            throw LinuxHelperBrokerException("Linux helper caller identity did not match the desktop user")
        }
    }

    private fun handleResponse(frame: JSONObject) {
        if (!ready.isDone || ready.isCompletedExceptionally) {
            throw LinuxHelperBrokerException("Linux helper returned a response before readiness")
        }
        val requestId = frame.optString("requestId")
        if (!isLeaseId(requestId)) throw LinuxHelperBrokerException("Linux helper returned an invalid request identity")
        val responseFuture = pending[requestId] ?: return
        val ok = frame.opt("ok")
        if (ok !is Boolean) {
            throw LinuxHelperBrokerException("Linux helper response has no status")
        }
        if (!ok) {
            val keys = frame.keys().asSequence().toSet()
            val legacy = keys == setOf("requestId", "ok", "error")
            val structured = keys == setOf("requestId", "ok", "error", "error_code", "error_params")
            if (!legacy && !structured) {
                throw LinuxHelperBrokerException("Linux helper returned an invalid error response")
            }
            val rawError = frame.opt("error") as? String
                ?: throw LinuxHelperBrokerException("Linux helper returned an invalid error response")
            val error = rawError.take(MAX_ERROR_CHARS).replace('\n', ' ').replace('\r', ' ')
            val code = if (structured) {
                frame.opt("error_code") as? String
                    ?: throw LinuxHelperBrokerException("Linux helper returned an invalid error response")
            } else {
                "HELPER_FAILED"
            }
            val params = if (structured) {
                frame.optJSONObject("error_params")
                    ?: throw LinuxHelperBrokerException("Linux helper returned invalid error parameters")
            } else {
                JSONObject()
            }
            if (code !in HELPER_ERROR_CODES || !hasSafeErrorParams(code, params)) {
                throw LinuxHelperBrokerException("Linux helper returned an unsupported error code")
            }
            val dependency = LinuxHelperDependency.fromCode(code, params) ?: LinuxHelperDependency.fromResponse(error)
            responseFuture.completeExceptionally(
                LinuxHelperBrokerException(
                    dependency?.installHint ?: linuxHelperFailureText(code, params),
                    missingDependency = dependency,
                    errorCode = code,
                    conflictInterface = params.opt("interface") as? String,
                    conflictOwner = params.opt("owner") as? String,
                    handoverManager = params.opt("handoverManager") as? String,
                    residualRule = if (code == "ROUTING_POLICY_UNVERIFIED") residualRoutingRule(params) else null,
                ),
            )
            return
        }
        if (!hasExactFields(frame, setOf("requestId", "ok", "result"))) {
            throw LinuxHelperBrokerException("Linux helper returned an invalid operation result")
        }
        val result = frame.optJSONObject("result")
            ?: throw LinuxHelperBrokerException("Linux helper returned an invalid operation result")
        responseFuture.complete(Response(requestId, result))
    }

    private fun parseReady(result: JSONObject): LinuxHelperReady {
        if (result.keys().asSequence().any { it !in READY_METADATA_FIELDS }) {
            throw LinuxHelperBrokerException("Linux helper returned unexpected readiness metadata")
        }
        val readyValue = if (result.has("ready")) {
            result.opt("ready") as? String
                ?: throw LinuxHelperBrokerException("Linux helper returned invalid readiness metadata")
        } else {
            null
        }
        val pid = if (result.has("pid")) {
            result.integer("pid")?.takeIf { it > 0 }
                ?: throw LinuxHelperBrokerException("Linux helper returned an invalid process identity")
        } else {
            null
        }
        val port = if (result.has("port")) {
            result.integer("port")?.takeIf { it in 1L..MAX_PORT }?.toInt()
                ?: throw LinuxHelperBrokerException("Linux helper returned an invalid port")
        } else {
            null
        }
        val encodedToken = if (result.has("token")) {
            result.opt("token") as? String
                ?: throw LinuxHelperBrokerException("Linux helper returned invalid session credentials")
        } else {
            null
        }
        val token = encodedToken?.let {
            LinuxHelperRelayToken.decodeAndClear(it.toByteArray(Charsets.US_ASCII))
                ?: throw LinuxHelperBrokerException("Linux helper returned invalid session credentials")
        }
        return LinuxHelperReady(readyValue, pid, port, token)
    }

    private fun failBroker(failureCause: Throwable, recordDiagnostic: Boolean = true) {
        // Authorization alone cannot create a lease. Classify EOF and process exit identically
        // before publishing the failure, even if a buffered ready frame arrives afterwards.
        val terminal = synchronized(stateLock) {
            val cause = if (!readyReceived && (failureCause as? LinuxHelperBrokerException)?.helperDidNotRun != true) {
                LinuxHelperBrokerException(
                    "${failureCause.message ?: "Linux helper failed before readiness"}; no lease was created",
                    failureCause,
                    helperDidNotRun = true,
                )
            } else {
                failureCause
            }
            if (!failure.compareAndSet(null, cause)) return
            cause
        }
        runCatching {
            onBrokerFailure?.invoke(readyReceived && !cleanupCompleted)
        }
        completeBrokerFailure(terminal, recordDiagnostic)
    }

    private fun completeBrokerFailure(failureCause: Throwable, recordDiagnostic: Boolean) {
        if (recordDiagnostic) recordFailure("Linux helper session broker failed", failureCause)
        authorizationReady.completeExceptionally(failureCause)
        ready.completeExceptionally(failureCause)
        pending.forEach { (_, future) -> future.completeExceptionally(failureCause) }
        pending.clear()
        leases.values.forEach { lease -> lease.exitSignal.completeExceptionally(failureCause) }
        // Keep potentially owned leases until recovery finishes. Concurrent stop callers must
        // share the same recovery future even after the broker has failed.
        if (!readyReceived) leases.clear()
    }

    private fun recordFailure(message: String, failureCause: Throwable) {
        if (!loggedFailures.add(failureCause)) return
        runCatching { diagnosticLogger(message, failureCause) }
    }

    internal fun recordShutdownFailure(failureCause: Throwable) {
        recordFailure("Linux helper lease cleanup failed during shutdown", failureCause)
    }

    private fun hasExactFields(frame: JSONObject, expected: Set<String>): Boolean =
        frame.keys().asSequence().toSet() == expected

    private fun checkAvailable() {
        failure.get()?.let { throw it }
        if (closed.get()) throw LinuxHelperBrokerException("Linux helper session broker is closed")
    }

    @Synchronized
    override fun close() {
        if (closeCompleted) return
        val launching = synchronized(stateLock) {
            closed.set(true)
            launchAttempted
        }
        if (launching) awaitLaunchForShutdown()
        process?.let { launched ->
            if (readyReceived) {
                signalBrokerShutdown()
            } else {
                failBroker(LinuxHelperBrokerException("Linux helper session broker closed"), recordDiagnostic = false)
                terminateUnreadyBroker()
            }
            awaitProcessShutdown(launched)
        }
        failBroker(LinuxHelperBrokerException("Linux helper session broker closed"), recordDiagnostic = false)
        closeCompleted = true
    }

    private fun awaitLaunchForShutdown() {
        try {
            launchFinished.get(shutdownTimeoutMillis, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            throw LinuxHelperBrokerException("Linux helper launch is still in progress during shutdown")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw LinuxHelperBrokerException("Linux helper shutdown was interrupted during launch")
        }
    }

    private fun awaitProcessShutdown(launched: Process) {
        val exited = try {
            launched.waitFor(shutdownTimeoutMillis, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            failBroker(LinuxHelperBrokerException("Linux helper cleanup was interrupted during shutdown"))
            Thread.currentThread().interrupt()
            throw LinuxHelperBrokerException(
                "Linux helper cleanup was interrupted; helper remains alive to finish cleanup",
            )
        }
        if (!exited) {
            val cleanupFailure = LinuxHelperBrokerException("Linux helper did not finish lease cleanup before shutdown")
            failBroker(cleanupFailure)
            throw cleanupFailure
        }
        checkProcessShutdown(launched)
    }

    private fun checkProcessShutdown(launched: Process) {
        val helperNeverRan = (failure.get() as? LinuxHelperBrokerException)?.helperDidNotRun == true &&
            !readyReceived
        if (launched.exitValue() != 0 && !helperNeverRan) {
            val cleanupFailure = LinuxHelperBrokerException(
                "Linux helper reported failed lease cleanup during shutdown",
            )
            failBroker(cleanupFailure)
            throw cleanupFailure
        }
        cleanupCompleted = launched.exitValue() == 0 && !helperNeverRan
    }

    private fun brokerExitFailure(exitCode: Int, cause: Throwable? = null): LinuxHelperBrokerException {
        val code = when {
            authorizationReceived -> null
            exitCode == 80 -> AUTH_AGENT_DISPLAY_UNAVAILABLE
            exitCode == 81 -> AUTH_AGENT_REGISTRATION_FAILED
            exitCode == 82 -> AUTH_AGENT_SECURITY_FAILED
            exitCode == 83 -> AUTH_AGENT_LAUNCH_FAILED
            exitCode == 84 -> AUTH_AGENT_REQUEST_REJECTED
            exitCode == 85 -> AUTH_AGENT_NO_PROMPT
            exitCode == 86 -> AUTH_AGENT_AUTHENTICATION_FAILED
            exitCode == PKEXEC_AUTHORIZATION_DENIED -> POLKIT_CANCELLED
            exitCode == PKEXEC_ERROR -> POLKIT_FAILED
            else -> null
        }
        return LinuxHelperBrokerException(
            code?.let { linuxHelperFailureText(it, JSONObject()) }
                ?: "Linux helper session broker exited with status $exitCode",
            cause,
            helperDidNotRun = !readyReceived && isAuthorizationExit(exitCode),
            errorCode = code,
        )
    }

    private fun drainDiagnostics(input: InputStream) {
        drainLinuxHelperDiagnostics(input, ::recordFailure, engineLogLogger)
    }

    private fun <T> await(future: CompletableFuture<T>, timeoutMillis: Long, action: String): T =
        awaitNanos(future, TimeUnit.MILLISECONDS.toNanos(timeoutMillis), action)

    private fun <T> awaitNanos(future: CompletableFuture<T>, timeoutNanos: Long, action: String): T {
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

    private companion object {
        const val PROTOCOL_VERSION = 1
        const val MAX_FRAME_BYTES = 1_048_576
        const val MAX_ERROR_CHARS = 512
        const val MAX_PORT = 65_535
        val AUTH_AGENT_EXIT_CODES = 80..86
        const val PKEXEC_AUTHORIZATION_DENIED = 126
        const val PKEXEC_ERROR = 127
        const val EXIT_STATUS_WAIT_MILLIS = 250L
        const val STARTUP_TERMINATION_GRACE_MILLIS = 250L
        const val MAX_REQUEST_WRITE_TIMEOUT_MILLIS = 5_000L
        const val CLEANUP_TIMEOUT_MILLIS = 120_000L
        const val MAX_DIAGNOSTIC_FRAME_BYTES = 8_192
        val READY_METADATA_FIELDS = setOf("ready", "pid", "port", "token")

        fun isAuthorizationExit(exitCode: Int): Boolean =
            exitCode in AUTH_AGENT_EXIT_CODES ||
                exitCode == PKEXEC_AUTHORIZATION_DENIED ||
                exitCode == PKEXEC_ERROR

        fun readBoundedLine(input: InputStream, maxBytes: Int): String {
            val bytes = ByteArrayOutputStream()
            while (true) {
                val value = input.read()
                if (value < 0) throw EOFException("Linux helper session broker closed its output")
                if (value == '\n'.code) {
                    val line = bytes.toByteArray()
                    val length = if (line.lastOrNull() == '\r'.code.toByte()) line.size - 1 else line.size
                    return try {
                        line.decodeToString(endIndex = length, throwOnInvalidSequence = true)
                    } catch (invalid: java.nio.charset.CharacterCodingException) {
                        throw LinuxHelperBrokerException("Linux helper returned an invalid protocol frame", invalid)
                    }
                }
                if (bytes.size() >= maxBytes) {
                    throw LinuxHelperBrokerException("Linux helper frame exceeded its size limit")
                }
                bytes.write(value)
            }
        }
    }
}

private val LINUX_HELPER_INTERFACE = Regex("(?i:ozero)[A-Za-z0-9_.-]{0,10}")

internal fun validateLinuxHelperInterfaceName(name: String) {
    require(LINUX_HELPER_INTERFACE.matches(name)) { "Invalid Linux interface name" }
}

private fun isLeaseId(value: String): Boolean =
    runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)

internal fun validateLinuxHelperLeaseId(leaseId: String) {
    require(isLeaseId(leaseId)) {
        "Invalid Linux helper lease identifier"
    }
}
