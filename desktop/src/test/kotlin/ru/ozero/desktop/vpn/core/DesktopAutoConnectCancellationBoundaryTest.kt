package ru.ozero.desktop.vpn.core

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopAutoConnectCoordinator.Result

class DesktopAutoConnectCancellationBoundaryTest {
    @Test
    fun `closing completes an accepted request that never reached the worker`() {
        val worker = Executors.newSingleThreadExecutor()
        val releaseWorker = CountDownLatch(1)
        worker.execute {
            try {
                releaseWorker.await()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        DesktopAutoConnectCoordinator(worker).use { coordinator ->
            try {
                val queued = coordinator.connect(
                    listOf("WARP"),
                    eligible = { error("must not inspect engine after shutdown") },
                    allowFallback = false,
                    start = { error("must not open engine after shutdown") },
                )
                assertFalse(queued.isDone)
                coordinator.close()
                assertTrue(queued.isDone)
                assertEquals(Result.Cancelled, queued.getNow(null))
            } finally {
                releaseWorker.countDown()
            }
        }
    }

    @Test
    fun `closing does not finish an already started request until cleanup is acknowledged`() {
        val started = CompletableFuture<Unit>()
        val outcome = CompletableFuture<DesktopEngineStartOutcome>()
        DesktopAutoConnectCoordinator().use { coordinator ->
            val running = coordinator.connect(
                listOf("WARP"),
                eligible = { true },
                allowFallback = false,
                start = {
                    started.complete(Unit)
                    outcome
                },
                cancelEngine = { true },
            )
            try {
                started.get(5, TimeUnit.SECONDS)
                coordinator.close()
                assertFalse(running.isDone)
            } finally {
                outcome.complete(DesktopEngineStartOutcome.Failed(false, "cleanup incomplete"))
            }
            assertEquals(Result.Blocked("WARP", "cleanup incomplete"), running.get(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `eligibility failure releases the attempt and cancellation takes precedence over that failure`() {
        DesktopAutoConnectCoordinator().use { coordinator ->
            assertFalse(coordinator.cancel())
            val failure = IllegalStateException("eligibility")
            for (cancel in listOf(false, true)) {
                val result = coordinator.connect(
                    listOf("WARP"),
                    eligible = {
                        if (cancel) check(coordinator.cancel())
                        throw failure
                    },
                    allowFallback = true,
                    start = { error("ineligible") },
                )
                if (cancel) {
                    assertEquals(Result.Cancelled, result.get(5, TimeUnit.SECONDS))
                } else {
                    val error = assertThrows(ExecutionException::class.java) { result.get(5, TimeUnit.SECONDS) }
                    assertSame(failure, error.cause)
                }
                assertFalse(coordinator.cancel())
            }
            val retry = coordinator.connect(
                listOf("WARP"),
                eligible = { true },
                allowFallback = false,
                start = { CompletableFuture.completedFuture(DesktopEngineStartOutcome.Started) },
            )
            assertEquals(Result.Connected("WARP"), retry.get(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `concurrent requests are rejected and cancellation cannot hide unconfirmed cleanup`() {
        val blocked = Result.Blocked("WARP", "cleanup required")
        val unknown = Result.Blocked(
            "WARP",
            "Результат запуска неизвестен, очистка не подтверждена (CompletionException).",
        )
        val outcomes = listOf(
            DesktopEngineStartOutcome.Rejected to Result.Cancelled,
            DesktopEngineStartOutcome.Failed(false, blocked.message) to blocked,
            null to unknown,
        )
        DesktopAutoConnectCoordinator().use { coordinator ->
            for ((outcome, expected) in outcomes) {
                verifyCancellation(coordinator, outcome, expected)
            }
        }
    }

    private fun verifyCancellation(
        coordinator: DesktopAutoConnectCoordinator,
        outcome: DesktopEngineStartOutcome?,
        expected: Result,
    ) {
        val started = CompletableFuture<String>()
        val pending = CompletableFuture<DesktopEngineStartOutcome>()
        val starts = mutableListOf<String>()
        val cancellations = mutableListOf<String>()
        fun connect() = coordinator.connect(
            listOf("WARP", "OPERA"),
            eligible = { true },
            allowFallback = true,
            start = {
                starts += it
                started.complete(it)
                pending
            },
            cancelEngine = {
                cancellations += it
                true
            },
        )
        val attempt = connect()
        try {
            assertEquals("WARP", started.get(5, TimeUnit.SECONDS))
            assertEquals(Result.AlreadyRunning, connect().get(5, TimeUnit.SECONDS))
            assertTrue(coordinator.cancel())
            assertFalse(coordinator.cancel())
        } finally {
            if (outcome == null) {
                pending.completeExceptionally(IllegalStateException("private"))
            } else {
                pending.complete(outcome)
            }
        }
        assertEquals(expected, attempt.get(5, TimeUnit.SECONDS))
        assertEquals(listOf("WARP"), starts)
        assertEquals(starts, cancellations)
    }

    @Test
    fun `cancelled or causeless engine futures block fallback without leaking diagnostics`() {
        val cancelled = CompletableFuture<DesktopEngineStartOutcome>().apply { cancel(false) }
        val failed = CompletableFuture.failedFuture<DesktopEngineStartOutcome>(CompletionException("private", null))
        DesktopAutoConnectCoordinator().use { coordinator ->
            for ((future, type) in listOf(cancelled to "CancellationException", failed to "CompletionException")) {
                val result = coordinator.connect(
                    listOf("WARP", "OPERA"),
                    eligible = { true },
                    allowFallback = true,
                    start = { future },
                ).get(5, TimeUnit.SECONDS)
                assertEquals(
                    Result.Blocked("WARP", "Результат запуска неизвестен, очистка не подтверждена ($type)."),
                    result,
                )
            }
        }
        assertEquals(
            "WARP сейчас недоступен.",
            DesktopAutoConnectCoordinator.noEligibleEngineMessage(listOf("WARP"), "WARP", false, " ... "),
        )
    }
}
