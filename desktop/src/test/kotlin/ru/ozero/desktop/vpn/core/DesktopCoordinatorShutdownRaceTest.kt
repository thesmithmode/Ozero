package ru.ozero.desktop.vpn.core

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopCoordinatorShutdownRaceTest {
    @Test
    fun `queued attempt is completed at shutdown even if worker later invokes its runnable`() {
        val worker = Executors.newSingleThreadExecutor()
        val occupied = CountDownLatch(1)
        val release = CountDownLatch(1)
        worker.submit {
            occupied.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }
        val coordinator = DesktopAutoConnectCoordinator(worker)
        try {
            assertTrue(occupied.await(5, TimeUnit.SECONDS))
            val future = coordinator.connect(
                listOf("WARP"),
                { error("A queued attempt must not evaluate eligibility after shutdown") },
                true,
                start = { error("A queued attempt must never start after shutdown") },
            )
            assertFalse(future.isDone)
            coordinator.beginShutdown()
            assertEquals(DesktopAutoConnectCoordinator.Result.Cancelled, future.get(5, TimeUnit.SECONDS))
            release.countDown()
            worker.submit {}.get(5, TimeUnit.SECONDS)
            assertTrue(coordinator.isClosing)
        } finally {
            release.countDown()
            coordinator.close()
        }
    }

    @Test
    fun `eligibility exception during cancellation completes cleanly and next attempt can run`() {
        DesktopAutoConnectCoordinator().use { coordinator ->
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val result = coordinator.connect(
                listOf("WARP"),
                {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    error("Eligibility unavailable")
                },
                true,
                start = { error("Must never start") },
            )
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                assertTrue(coordinator.cancel())
            } finally {
                release.countDown()
            }
            assertEquals(DesktopAutoConnectCoordinator.Result.Cancelled, result.get(5, TimeUnit.SECONDS))
            val next = coordinator.connect(
                listOf("OPERA"),
                { error("Unexpected eligibility failure") },
                false,
                start = { error("Must never start") },
            )
            val failure = assertThrows(ExecutionException::class.java) { next.get(5, TimeUnit.SECONDS) }
            assertEquals("Unexpected eligibility failure", failure.cause?.message)
            val retry = coordinator.connect(
                listOf("FPTN"),
                { true },
                false,
                start = { CompletableFuture.completedFuture(DesktopEngineStartOutcome.Started) },
            )
            assertEquals(DesktopAutoConnectCoordinator.Result.Connected("FPTN"), retry.get(5, TimeUnit.SECONDS))
        }
    }
}
