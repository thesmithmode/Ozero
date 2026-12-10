package ru.ozero.desktop.vpn.core

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import ru.ozero.desktop.settings.DesktopApplicationExceptionLogging

internal sealed interface DesktopEngineStartOutcome {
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
    ) : DesktopEngineStartOutcome
}

internal class DesktopAutoConnectCoordinator(
    private val worker: ExecutorService = Executors.newSingleThreadExecutor { task ->
        Thread(task, "ozero-desktop-auto-connect").apply { isDaemon = true }
    },
) : AutoCloseable {
    sealed interface Result {
        data class Connected(val engineId: String) : Result
        data class Exhausted(val lastFailure: String) : Result
        data class Blocked(val engineId: String, val message: String) : Result
        data object AlreadyRunning : Result
        data object Cancelled : Result
    }

    private class Attempt(val cancelEngine: (String) -> Boolean) {
        val result = CompletableFuture<Result>()
        var cancellationRequested = false
        var currentEngineId: String? = null
    }

    private val lock = Any()
    private var activeAttempt: Attempt? = null

    fun connect(
        priority: List<String>,
        eligible: (String) -> Boolean,
        allowFallback: Boolean,
        noEligibleEngineMessage: String = NO_CONFIGURED_ENGINE,
        start: (String) -> CompletableFuture<DesktopEngineStartOutcome>,
        cancelEngine: (String) -> Boolean = { false },
    ): CompletableFuture<Result> {
        val attempt = Attempt(cancelEngine)
        synchronized(lock) {
            if (activeAttempt != null) {
                return CompletableFuture.completedFuture(Result.AlreadyRunning)
            }
            activeAttempt = attempt
        }

        try {
            worker.execute {
                val result = try {
                    runAttempt(attempt, priority, eligible, allowFallback, noEligibleEngineMessage, start)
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
        if (attempt.cancellationRequested) return false
        val engineId = attempt.currentEngineId
        if (engineId == null) {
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

    private fun runAttempt(
        attempt: Attempt,
        priority: List<String>,
        eligible: (String) -> Boolean,
        allowFallback: Boolean,
        noEligibleEngineMessage: String,
        start: (String) -> CompletableFuture<DesktopEngineStartOutcome>,
    ): Result {
        val candidates = priority.distinct().filter(eligible)
        if (isCancellationRequested(attempt)) return Result.Cancelled
        if (candidates.isEmpty()) return Result.Exhausted(noEligibleEngineMessage)

        var lastFailure = ENGINE_DID_NOT_START
        for ((index, engineId) in candidates.withIndex()) {
            val startFuture = synchronized(lock) {
                if (attempt.cancellationRequested) {
                    null
                } else {
                    attempt.currentEngineId = engineId
                    try {
                        start(engineId)
                    } catch (failure: Throwable) {
                        attempt.currentEngineId = null
                        return@synchronized failure
                    }
                }
            }
            if (startFuture == null) return Result.Cancelled
            if (startFuture is Throwable) {
                return Result.Blocked(
                    engineId,
                    "Результат запуска неизвестен, очистка не подтверждена (${startFuture.javaClass.simpleName}).",
                )
            }

            val outcome = try {
                (startFuture as CompletableFuture<DesktopEngineStartOutcome>).join()
            } catch (failure: Throwable) {
                if (!releaseEngineIfActive(attempt)) {
                    return Result.Blocked(
                        engineId,
                        "Результат запуска неизвестен, очистка не подтверждена (${failure.javaClass.simpleName}).",
                    )
                }
                val cause = (failure as? CompletionException)?.cause ?: failure
                return Result.Blocked(
                    engineId,
                    "Результат запуска неизвестен, очистка не подтверждена (${cause.javaClass.simpleName}).",
                )
            }

            when (outcome) {
                DesktopEngineStartOutcome.Started -> return Result.Connected(engineId)
                DesktopEngineStartOutcome.Rejected -> {
                    if (!releaseEngineIfActive(attempt)) return Result.Cancelled
                    return Result.Blocked(engineId, "Протокол не запустился: состояние сеанса изменилось.")
                }
                DesktopEngineStartOutcome.Cancelled -> {
                    releaseEngineIfActive(attempt)
                    return Result.Cancelled
                }
                is DesktopEngineStartOutcome.Failed -> {
                    if (!releaseEngineIfActive(attempt)) {
                        return if (outcome.cleanupComplete) {
                            Result.Cancelled
                        } else {
                            Result.Blocked(engineId, outcome.message)
                        }
                    }
                    if (!outcome.cleanupComplete) return Result.Blocked(engineId, outcome.message)
                    when (outcome.errorCode) {
                        "ROUTE_CONFLICT", "ROUTING_POLICY_UNVERIFIED",
                        "RESOLVER_UNAVAILABLE", "RESOLVER_ACCESS_DENIED",
                        -> return Result.Blocked(engineId, outcome.message)
                    }
                    lastFailure = outcome.message
                    if (!allowFallback || index == candidates.lastIndex) return Result.Exhausted(lastFailure)
                }
            }
        }
        return Result.Exhausted(lastFailure)
    }

    private fun isCancellationRequested(attempt: Attempt): Boolean = synchronized(lock) {
        attempt.cancellationRequested
    }

    private fun releaseEngineIfActive(attempt: Attempt): Boolean = synchronized(lock) {
        if (attempt.cancellationRequested) {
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
        worker.shutdownNow()
    }

    companion object {
        fun noEligibleEngineMessage(
            priority: List<String>,
            manualEngineId: String?,
            warpCanConnect: Boolean,
            warpUnavailableReason: String,
        ): String = if (
            (manualEngineId == null || manualEngineId == "WARP") &&
            "WARP" in priority &&
            !warpCanConnect
        ) {
            "WARP сейчас недоступен: $warpUnavailableReason. " +
                "Установите требуемый системный компонент или устраните указанную причину."
        } else {
            NO_CONFIGURED_ENGINE
        }

        const val NO_CONFIGURED_ENGINE =
            "Нет настроенного протокола. Настройте WARP, Opera, MASQUE или другой протокол в настройках " +
                "либо импортируйте профиль."
        const val ENGINE_DID_NOT_START = "Протокол не запустился."
    }
}
