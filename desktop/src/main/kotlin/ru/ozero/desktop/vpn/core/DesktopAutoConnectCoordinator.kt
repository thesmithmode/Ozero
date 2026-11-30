package ru.ozero.desktop.vpn.core

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal sealed interface DesktopEngineStartOutcome {
    data object Started : DesktopEngineStartOutcome
    data object Rejected : DesktopEngineStartOutcome
    data class Failed(val cleanupComplete: Boolean, val message: String) : DesktopEngineStartOutcome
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
    }

    private val running = AtomicBoolean()

    fun connect(
        priority: List<String>,
        eligible: (String) -> Boolean,
        allowFallback: Boolean,
        start: (String) -> CompletableFuture<DesktopEngineStartOutcome>,
    ): CompletableFuture<Result> {
        if (!running.compareAndSet(false, true)) {
            return CompletableFuture.completedFuture(Result.AlreadyRunning)
        }
        return CompletableFuture.supplyAsync({
            try {
                val candidates = priority.distinct().filter(eligible)
                if (candidates.isEmpty()) return@supplyAsync Result.Exhausted("No configured desktop engine is available.")
                var lastFailure = "The desktop engine could not start."
                for ((index, engineId) in candidates.withIndex()) {
                    val outcome = try {
                        start(engineId).join()
                    } catch (failure: Throwable) {
                        val cause = (failure as? CompletionException)?.cause ?: failure
                        return@supplyAsync Result.Blocked(
                            engineId,
                            "The startup result is unknown; cleanup could not be confirmed (${cause.javaClass.simpleName}).",
                        )
                    }
                    when (outcome) {
                        DesktopEngineStartOutcome.Started -> return@supplyAsync Result.Connected(engineId)
                        DesktopEngineStartOutcome.Rejected -> return@supplyAsync Result.Blocked(
                            engineId,
                            "The engine did not start; the desktop session state changed.",
                        )
                        is DesktopEngineStartOutcome.Failed -> {
                            if (!outcome.cleanupComplete) {
                                return@supplyAsync Result.Blocked(engineId, outcome.message)
                            }
                            lastFailure = outcome.message
                            if (!allowFallback || index == candidates.lastIndex) {
                                return@supplyAsync Result.Exhausted(lastFailure)
                            }
                        }
                    }
                }
                Result.Exhausted(lastFailure)
            } finally {
                running.set(false)
            }
        }, worker)
    }

    override fun close() {
        worker.shutdownNow()
    }
}
