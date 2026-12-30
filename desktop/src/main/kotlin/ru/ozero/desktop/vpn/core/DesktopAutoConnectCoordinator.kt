package ru.ozero.desktop.vpn.core

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import ru.ozero.desktop.settings.DesktopApplicationExceptionLogging
import ru.ozero.desktop.vpn.linux.linuxHelperFailureDetails
import ru.ozero.desktop.vpn.linux.linuxLocalAuthorizationErrorCodes

internal sealed interface DesktopEngineStartOutcome {
    enum class FailureReason { INPUT_CHANGED }
    data object Started : DesktopEngineStartOutcome
    data object Rejected : DesktopEngineStartOutcome
    data object Cancelled : DesktopEngineStartOutcome
    data class Failed(
        val cleanupComplete: Boolean,
        val message: String,
        val errorCode: String? = null,
        val conflictInterface: String? = null,
        val conflictOwner: String? = null,
        val handoverManager: String? = null,
        val conflictAdapterDescription: String? = null,
        val reason: FailureReason? = null,
    ) : DesktopEngineStartOutcome
}

internal fun nativeStartupFailureOutcome(
    engine: String,
    cleanupComplete: Boolean,
    safeError: String?,
    failure: Throwable?,
): DesktopEngineStartOutcome.Failed {
    val details = linuxHelperFailureDetails(failure)
    return DesktopEngineStartOutcome.Failed(
        errorCode = details?.errorCode,
        conflictInterface = details?.conflictInterface,
        conflictOwner = details?.conflictOwner,
        handoverManager = details?.handoverManager,
        cleanupComplete = cleanupComplete,
        message = safeError?.takeIf(String::isNotBlank) ?: if (cleanupComplete) {
            "Не удалось запустить $engine."
        } else {
            "Не удалось полностью очистить $engine-сеанс. Нажмите «Отключить» повторно."
        },
    )
}

internal class DesktopAutoConnectCoordinator(
    private val worker: ExecutorService = Executors.newSingleThreadExecutor { task ->
        Thread(task, "ozero-desktop-auto-connect").apply { isDaemon = true }
    },
) : AutoCloseable {
    sealed interface Result {
        data class Connected(val engineId: String) : Result
        data class Exhausted(val lastFailure: String, val cleanupComplete: Boolean = false) : Result
        data class Blocked(val engineId: String, val message: String) : Result
        data object AlreadyRunning : Result
        data object Cancelled : Result
    }

    private class Attempt(val cancelEngine: (String) -> Boolean) {
        val result = CompletableFuture<Result>()
        var workerStarted = false
        var cancellationRequested = false
        var currentEngineId: String? = null
    }

    private sealed interface StartPreparation {
        data object Cancelled : StartPreparation
        data class Started(val future: CompletableFuture<DesktopEngineStartOutcome>) : StartPreparation
        data class Failed(val failure: Throwable) : StartPreparation
    }

    private sealed interface EngineDecision {
        data class Finished(val result: Result) : EngineDecision
        data class Retry(val failureMessage: String) : EngineDecision
    }

    private val lock = Any()
    private var activeAttempt: Attempt? = null
    private var closing = false
    val isClosing: Boolean get() = synchronized(lock) { closing }

    fun connect(
        priority: List<String>,
        eligible: (String) -> Boolean,
        allowFallback: Boolean,
        noEligibleEngineMessage: String = NO_CONFIGURED_ENGINE,
        start: (String) -> CompletableFuture<DesktopEngineStartOutcome>,
        cancelEngine: (String) -> Boolean = { false },
        selectionCurrent: () -> Boolean = { true },
        retainStaleFailure: (String, DesktopEngineStartOutcome.Failed) -> Boolean = { _, _ -> false },
        onOutcome: (String, DesktopEngineStartOutcome) -> Unit = { _, _ -> },
    ): CompletableFuture<Result> {
        val attempt = Attempt(cancelEngine)
        synchronized(lock) {
            if (closing) return CompletableFuture.completedFuture(Result.Cancelled)
            if (activeAttempt != null) {
                return CompletableFuture.completedFuture(Result.AlreadyRunning)
            }
            activeAttempt = attempt
        }

        try {
            worker.execute {
                synchronized(lock) {
                    if (closing) return@execute
                    attempt.workerStarted = true
                }
                val result = try {
                    runAttempt(
                        attempt, priority, eligible, allowFallback, noEligibleEngineMessage, start,
                        selectionCurrent, retainStaleFailure, onOutcome,
                    )
                } catch (failure: Throwable) {
                    if (isCancellationRequested(attempt)) {
                        Result.Cancelled
                    } else {
                        finishAttemptExceptionally(attempt, failure)
                        null
                    }
                }
                if (result != null) finishAttempt(attempt, result)
            }
        } catch (failure: Throwable) {
            finishAttempt(
                attempt,
                Result.Blocked(
                    "",
                    "Не удалось запланировать подключение (${failure.javaClass.simpleName}).",
                ),
            )
        }
        return attempt.result
    }

    fun cancel(): Boolean = synchronized(lock) {
        val attempt = activeAttempt ?: return false
        cancelAttempt(attempt)
    }

    /** Refuse a stale dialog's cancellation after its coordinator attempt has completed. */
    fun cancel(expected: CompletableFuture<Result>): Boolean = synchronized(lock) {
        val attempt = activeAttempt?.takeIf { it.result === expected } ?: return false
        cancelAttempt(attempt)
    }

    private fun cancelAttempt(attempt: Attempt): Boolean {
        if (attempt.cancellationRequested) return false
        val engineId = attempt.currentEngineId
        return if (engineId == null) {
            attempt.cancellationRequested = true
            true
        } else {
            val accepted = try {
                attempt.cancelEngine(engineId)
            } catch (failure: Throwable) {
                DesktopApplicationExceptionLogging.recordCaught(
                    "Auto connect",
                    "Cancel automatic connection attempt",
                    failure,
                )
                false
            }
            if (accepted) attempt.cancellationRequested = true
            accepted
        }
    }

    fun beginShutdown() {
        synchronized(lock) {
            closing = true
            val queued = activeAttempt
            if (queued != null && !queued.workerStarted) {
                // shutdownNow can drop a queued runnable without ever invoking it.
                finishAttempt(queued, Result.Cancelled)
                return
            }
        }
        cancel()
    }

    private fun runAttempt(
        attempt: Attempt,
        priority: List<String>,
        eligible: (String) -> Boolean,
        allowFallback: Boolean,
        noEligibleEngineMessage: String,
        start: (String) -> CompletableFuture<DesktopEngineStartOutcome>,
        selectionCurrent: () -> Boolean,
        retainStaleFailure: (String, DesktopEngineStartOutcome.Failed) -> Boolean,
        onOutcome: (String, DesktopEngineStartOutcome) -> Unit,
    ): Result {
        val candidates = priority.distinct().filter(eligible)
        if (isCancellationRequested(attempt)) return Result.Cancelled
        if (candidates.isEmpty()) return Result.Exhausted(noEligibleEngineMessage)

        var lastFailure = ENGINE_DID_NOT_START
        for ((index, engineId) in candidates.withIndex()) {
            if (!selectionCurrent()) return Result.Cancelled
            val isLastCandidate = index == candidates.lastIndex
            when (
                val decision = attemptEngine(
                    attempt, engineId, start, allowFallback, isLastCandidate, selectionCurrent, retainStaleFailure,
                    onOutcome,
                )
            ) {
                is EngineDecision.Finished -> return decision.result
                is EngineDecision.Retry -> lastFailure = decision.failureMessage
            }
        }
        return Result.Exhausted(lastFailure, cleanupComplete = true)
    }

    private fun attemptEngine(
        attempt: Attempt,
        engineId: String,
        start: (String) -> CompletableFuture<DesktopEngineStartOutcome>,
        allowFallback: Boolean,
        isLastCandidate: Boolean,
        selectionCurrent: () -> Boolean,
        retainStaleFailure: (String, DesktopEngineStartOutcome.Failed) -> Boolean,
        onOutcome: (String, DesktopEngineStartOutcome) -> Unit,
    ): EngineDecision = when (
        val preparation = prepareEngineStart(attempt, engineId, start)
    ) {
        StartPreparation.Cancelled -> EngineDecision.Finished(Result.Cancelled)
        is StartPreparation.Failed -> EngineDecision.Finished(
            unknownStartResult(engineId, preparation.failure),
        )
        is StartPreparation.Started -> awaitEngineStart(
            attempt,
            engineId,
            preparation.future,
            allowFallback,
            isLastCandidate,
            selectionCurrent,
            retainStaleFailure,
            onOutcome,
        )
    }

    private fun prepareEngineStart(
        attempt: Attempt,
        engineId: String,
        start: (String) -> CompletableFuture<DesktopEngineStartOutcome>,
    ): StartPreparation = synchronized(lock) {
        if (closing || attempt.cancellationRequested) return@synchronized StartPreparation.Cancelled

        attempt.currentEngineId = engineId
        try {
            StartPreparation.Started(start(engineId))
        } catch (failure: Throwable) {
            attempt.currentEngineId = null
            StartPreparation.Failed(failure)
        }
    }

    private fun awaitEngineStart(
        attempt: Attempt,
        engineId: String,
        startFuture: CompletableFuture<DesktopEngineStartOutcome>,
        allowFallback: Boolean,
        isLastCandidate: Boolean,
        selectionCurrent: () -> Boolean,
        retainStaleFailure: (String, DesktopEngineStartOutcome.Failed) -> Boolean,
        onOutcome: (String, DesktopEngineStartOutcome) -> Unit,
    ): EngineDecision {
        val outcome = try {
            startFuture.join()
        } catch (failure: Throwable) {
            if (!releaseEngineIfActive(attempt)) {
                return EngineDecision.Finished(unknownStartResult(engineId, failure))
            }
            val cause = (failure as? CompletionException)?.cause ?: failure
            return EngineDecision.Finished(unknownStartResult(engineId, cause))
        }
        if (!selectionCurrent() || isCancellationRequested(attempt)) {
            staleEngineDecision(attempt, engineId, outcome, allowFallback, retainStaleFailure)?.let { return it }
        } else if (
            outcome == DesktopEngineStartOutcome.Started || isRetryableFailure(outcome)
        ) {
            onOutcome(engineId, outcome)
        }
        return handleEngineOutcome(attempt, engineId, outcome, allowFallback, isLastCandidate)
    }

    private fun staleEngineDecision(
        attempt: Attempt,
        engineId: String,
        outcome: DesktopEngineStartOutcome,
        allowFallback: Boolean,
        retainStaleFailure: (String, DesktopEngineStartOutcome.Failed) -> Boolean,
    ): EngineDecision? {
        if (outcome == DesktopEngineStartOutcome.Started) {
            // Keep the committed owner and its protection without publishing a stale selection.
            return EngineDecision.Finished(
                Result.Blocked(engineId, "Протокол не запустился: состояние сеанса изменилось."),
            )
        }
        if (outcome is DesktopEngineStartOutcome.Failed && !outcome.cleanupComplete) return null
        if (!allowFallback && !isCancellationRequested(attempt)) {
            if (outcome is DesktopEngineStartOutcome.Failed && retainStaleFailure(engineId, outcome)) {
                return null
            }
        }
        return EngineDecision.Finished(Result.Cancelled)
    }

    private fun handleEngineOutcome(
        attempt: Attempt,
        engineId: String,
        outcome: DesktopEngineStartOutcome,
        allowFallback: Boolean,
        isLastCandidate: Boolean,
    ): EngineDecision = when (outcome) {
        DesktopEngineStartOutcome.Started -> EngineDecision.Finished(Result.Connected(engineId))
        DesktopEngineStartOutcome.Rejected -> {
            if (!releaseEngineIfActive(attempt)) {
                EngineDecision.Finished(Result.Cancelled)
            } else {
                EngineDecision.Finished(
                    Result.Blocked(engineId, "Протокол не запустился: состояние сеанса изменилось."),
                )
            }
        }
        DesktopEngineStartOutcome.Cancelled -> {
            releaseEngineIfActive(attempt)
            EngineDecision.Finished(Result.Cancelled)
        }
        is DesktopEngineStartOutcome.Failed -> handleEngineFailure(
            attempt,
            engineId,
            outcome,
            allowFallback,
            isLastCandidate,
        )
    }

    private fun handleEngineFailure(
        attempt: Attempt,
        engineId: String,
        failure: DesktopEngineStartOutcome.Failed,
        allowFallback: Boolean,
        isLastCandidate: Boolean,
    ): EngineDecision {
        if (!releaseEngineIfActive(attempt)) {
            val result = if (failure.cleanupComplete) {
                Result.Cancelled
            } else {
                Result.Blocked(engineId, failure.message)
            }
            return EngineDecision.Finished(result)
        }
        if (!failure.cleanupComplete) {
            return EngineDecision.Finished(Result.Blocked(engineId, failure.message))
        }
        if (failure.errorCode in NON_RETRYABLE_START_ERROR_CODES) {
            return EngineDecision.Finished(Result.Blocked(engineId, failure.message))
        }
        if (!allowFallback || isLastCandidate) {
            return EngineDecision.Finished(Result.Exhausted(failure.message, cleanupComplete = true))
        }
        return EngineDecision.Retry(failure.message)
    }

    private fun unknownStartResult(engineId: String, failure: Throwable): Result.Blocked = Result.Blocked(
        engineId,
        "Результат запуска неизвестен, очистка не подтверждена (${failure.javaClass.simpleName}).",
    )

    private fun isCancellationRequested(attempt: Attempt): Boolean = synchronized(lock) {
        closing || attempt.cancellationRequested
    }

    private fun releaseEngineIfActive(attempt: Attempt): Boolean = synchronized(lock) {
        if (closing || attempt.cancellationRequested) {
            false
        } else {
            attempt.currentEngineId = null
            true
        }
    }

    private fun finishAttempt(attempt: Attempt, result: Result) {
        synchronized(lock) {
            val finalResult = when {
                attempt.cancellationRequested && result is Result.Exhausted -> Result.Cancelled
                else -> result
            }
            attempt.currentEngineId = null
            if (activeAttempt === attempt) activeAttempt = null
            attempt.result.complete(finalResult)
        }
    }

    private fun finishAttemptExceptionally(attempt: Attempt, failure: Throwable) {
        synchronized(lock) {
            attempt.currentEngineId = null
            if (activeAttempt === attempt) activeAttempt = null
            if (attempt.cancellationRequested) {
                attempt.result.complete(Result.Cancelled)
            } else {
                attempt.result.completeExceptionally(failure)
            }
        }
    }

    override fun close() {
        beginShutdown()
        worker.shutdownNow()
    }

    companion object {
        internal fun isRetryableFailure(outcome: DesktopEngineStartOutcome): Boolean =
            outcome is DesktopEngineStartOutcome.Failed &&
                outcome.cleanupComplete &&
                outcome.errorCode !in NON_RETRYABLE_START_ERROR_CODES

        fun noEligibleEngineMessage(
            priority: List<String>,
            manualEngineId: String?,
            warpCanConnect: Boolean,
            warpUnavailableReason: String,
        ): String {
            if (manualEngineId != null && manualEngineId != "WARP") return NO_CONFIGURED_ENGINE
            if ("WARP" !in priority) return NO_CONFIGURED_ENGINE
            if (warpCanConnect) return NO_CONFIGURED_ENGINE
            val reason = warpUnavailableReason.trim().trimEnd('.', ' ')
            return if (reason.isEmpty()) "WARP сейчас недоступен." else "WARP сейчас недоступен: $reason."
        }

        const val NO_CONFIGURED_ENGINE =
            "Нет настроенного протокола. Настройте его в настройках или импортируйте профиль."
        const val ENGINE_DID_NOT_START = "Протокол не запустился."

        private val NON_RETRYABLE_START_ERROR_CODES = setOf(
            "ROUTE_CONFLICT",
            "ROUTING_POLICY_UNVERIFIED",
            "RESOLVER_UNAVAILABLE",
            "RESOLVER_ACCESS_DENIED",
        ) + linuxLocalAuthorizationErrorCodes
    }
}
