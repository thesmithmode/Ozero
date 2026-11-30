package ru.ozero.desktop.vpn.core

import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

class DesktopAutoEngineStartupTest {
    @Test
    fun `tries next engine only after a failure reports complete cleanup`() {
        val firstStarted = AtomicInteger()
        val secondStarted = AtomicInteger()

        val result = DesktopAutoEngineStartup.start(
            listOf(
                DesktopAutoEngineStartup.Attempt("first") {
                    firstStarted.incrementAndGet()
                    CompletableFuture.completedFuture(DesktopEngineStartOutcome.Failed(cleanupComplete = true))
                },
                DesktopAutoEngineStartup.Attempt("second") {
                    secondStarted.incrementAndGet()
                    CompletableFuture.completedFuture(DesktopEngineStartOutcome.Started)
                },
            ),
        ).get(1, TimeUnit.SECONDS)

        assertEquals(DesktopAutoEngineStartup.Result.Started("second"), result)
        assertEquals(1, firstStarted.get())
        assertEquals(1, secondStarted.get())
    }

    @Test
    fun `waits for a startup result before scheduling the next engine`() {
        val firstResult = CompletableFuture<DesktopEngineStartOutcome>()
        val secondStarted = AtomicInteger()
        val result = DesktopAutoEngineStartup.start(
            listOf(
                DesktopAutoEngineStartup.Attempt("first") { firstResult },
                DesktopAutoEngineStartup.Attempt("second") {
                    secondStarted.incrementAndGet()
                    CompletableFuture.completedFuture(DesktopEngineStartOutcome.Started)
                },
            ),
        )

        assertEquals(0, secondStarted.get())
        assertFalse(result.isDone)
        firstResult.complete(DesktopEngineStartOutcome.Failed(cleanupComplete = true))

        assertEquals(DesktopAutoEngineStartup.Result.Started("second"), result.get(1, TimeUnit.SECONDS))
        assertEquals(1, secondStarted.get())
    }

    @Test
    fun `does not try next engine while failed cleanup is retained`() {
        val secondStarted = AtomicInteger()
        val result = DesktopAutoEngineStartup.start(
            listOf(
                DesktopAutoEngineStartup.Attempt("first") {
                    CompletableFuture.completedFuture(DesktopEngineStartOutcome.Failed(cleanupComplete = false))
                },
                DesktopAutoEngineStartup.Attempt("second") {
                    secondStarted.incrementAndGet()
                    CompletableFuture.completedFuture(DesktopEngineStartOutcome.Started)
                },
            ),
        ).get(1, TimeUnit.SECONDS)

        assertEquals(
            DesktopAutoEngineStartup.Result.Blocked(
                "first",
                DesktopEngineStartOutcome.Failed(cleanupComplete = false),
            ),
            result,
        )
        assertEquals(0, secondStarted.get())
    }

    @Test
    fun `does not try next engine when previous engine rejects startup`() {
        val secondStarted = AtomicInteger()
        val result = DesktopAutoEngineStartup.start(
            listOf(
                DesktopAutoEngineStartup.Attempt("first") {
                    CompletableFuture.completedFuture(DesktopEngineStartOutcome.NotStarted)
                },
                DesktopAutoEngineStartup.Attempt("second") {
                    secondStarted.incrementAndGet()
                    CompletableFuture.completedFuture(DesktopEngineStartOutcome.Started)
                },
            ),
        ).get(1, TimeUnit.SECONDS)

        assertEquals(
            DesktopAutoEngineStartup.Result.Blocked("first", DesktopEngineStartOutcome.NotStarted),
            result,
        )
        assertEquals(0, secondStarted.get())
    }

    @Test
    fun `does not try next engine when startup outcome is unavailable`() {
        val secondStarted = AtomicInteger()
        val failedStart = CompletableFuture<DesktopEngineStartOutcome>().apply {
            completeExceptionally(IllegalStateException("startup result unavailable"))
        }
        val result = DesktopAutoEngineStartup.start(
            listOf(
                DesktopAutoEngineStartup.Attempt("first") { failedStart },
                DesktopAutoEngineStartup.Attempt("second") {
                    secondStarted.incrementAndGet()
                    CompletableFuture.completedFuture(DesktopEngineStartOutcome.Started)
                },
            ),
        ).get(1, TimeUnit.SECONDS)

        assertEquals(
            DesktopAutoEngineStartup.Result.Blocked(
                "first",
                DesktopEngineStartOutcome.Failed(cleanupComplete = false),
            ),
            result,
        )
        assertEquals(0, secondStarted.get())
    }
}
