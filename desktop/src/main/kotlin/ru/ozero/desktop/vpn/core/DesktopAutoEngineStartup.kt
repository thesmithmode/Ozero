package ru.ozero.desktop.vpn.core

import java.util.concurrent.CompletableFuture

internal object DesktopAutoEngineStartup {
    data class Attempt(
        val engineId: String,
        val start: () -> CompletableFuture<DesktopEngineStartOutcome>,
    )

    sealed interface Result {
        data class Started(val engineId: String) : Result
        data object Exhausted : Result
        data class Blocked(
            val engineId: String,
            val outcome: DesktopEngineStartOutcome,
        ) : Result
    }

    fun start(attempts: List<Attempt>): CompletableFuture<Result> {
        val result = CompletableFuture<Result>()
        startAt(attempts, 0, result)
        return result
    }

    private fun startAt(
        attempts: List<Attempt>,
        index: Int,
        result: CompletableFuture<Result>,
    ) {
        if (index >= attempts.size) {
            result.complete(Result.Exhausted)
            return
        }
        val attempt = attempts[index]
        val future = try {
            attempt.start()
        } catch (_: Throwable) {
            result.complete(Result.Blocked(attempt.engineId, DesktopEngineStartOutcome.Failed(cleanupComplete = false)))
            return
        }
        future.whenComplete { outcome, failure ->
            when {
                failure != null -> result.complete(
                    Result.Blocked(attempt.engineId, DesktopEngineStartOutcome.Failed(cleanupComplete = false)),
                )
                outcome == null -> result.complete(
                    Result.Blocked(attempt.engineId, DesktopEngineStartOutcome.Failed(cleanupComplete = false)),
                )
                outcome == DesktopEngineStartOutcome.Started -> result.complete(Result.Started(attempt.engineId))
                outcome is DesktopEngineStartOutcome.Failed && outcome.cleanupComplete ->
                    startAt(attempts, index + 1, result)
                else -> result.complete(Result.Blocked(attempt.engineId, outcome))
            }
        }
    }
}
