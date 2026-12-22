package ru.ozero.desktop.vpn.core

import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopAutoConnectCoordinatorEdgeTest {
    @Test
    fun `deduplicates priority before evaluating eligibility and starts each candidate once`() {
        val coordinator = DesktopAutoConnectCoordinator()
        val eligibleCalls = mutableListOf<String>()
        val starts = mutableListOf<String>()
        try {
            val result = coordinator.connect(
                priority = listOf("WARP", "WARP", "OPERA", "WARP"),
                eligible = {
                    eligibleCalls += it
                    true
                },
                allowFallback = true,
                start = { engine ->
                    starts += engine
                    CompletableFuture.completedFuture(DesktopEngineStartOutcome.Started)
                },
            ).get(5, TimeUnit.SECONDS)

            assertEquals(DesktopAutoConnectCoordinator.Result.Connected("WARP"), result)
            assertEquals(listOf("WARP", "OPERA"), eligibleCalls)
            assertEquals(listOf("WARP"), starts)
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun `synchronous start failure produces unknown result and never falls back`() {
        val coordinator = DesktopAutoConnectCoordinator()
        val starts = mutableListOf<String>()
        try {
            val result = coordinator.connect(
                priority = listOf("WARP", "OPERA"),
                eligible = { true },
                allowFallback = true,
                start = { engine ->
                    starts += engine
                    throw IllegalStateException("private diagnostic")
                },
            ).get(5, TimeUnit.SECONDS)

            assertEquals(listOf("WARP"), starts)
            assertEquals(
                DesktopAutoConnectCoordinator.Result.Blocked(
                    "WARP",
                    "Результат запуска неизвестен, очистка не подтверждена (IllegalStateException).",
                ),
                result,
            )
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun `exceptional start future produces unknown result and no fallback`() {
        val coordinator = DesktopAutoConnectCoordinator()
        val starts = mutableListOf<String>()
        try {
            val result = coordinator.connect(
                priority = listOf("WARP", "OPERA"),
                eligible = { true },
                allowFallback = true,
                start = { engine ->
                    starts += engine
                    CompletableFuture.failedFuture(IllegalArgumentException("private diagnostic"))
                },
            ).get(5, TimeUnit.SECONDS)

            assertEquals(listOf("WARP"), starts)
            assertEquals(
                DesktopAutoConnectCoordinator.Result.Blocked(
                    "WARP",
                    "Результат запуска неизвестен, очистка не подтверждена (IllegalArgumentException).",
                ),
                result,
            )
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun `executor rejection completes as blocked without retaining an active attempt`() {
        val worker = Executors.newSingleThreadExecutor().apply { shutdown() }
        val coordinator = DesktopAutoConnectCoordinator(worker)

        val rejected = coordinator.connect(
            priority = listOf("WARP"),
            eligible = { true },
            allowFallback = true,
            start = { CompletableFuture.completedFuture(DesktopEngineStartOutcome.Started) },
        ).get(1, TimeUnit.SECONDS)
        val retry = coordinator.connect(
            priority = listOf("WARP"),
            eligible = { false },
            allowFallback = true,
            start = { CompletableFuture.completedFuture(DesktopEngineStartOutcome.Started) },
        ).get(1, TimeUnit.SECONDS)

        assertEquals(
            DesktopAutoConnectCoordinator.Result.Blocked(
                "",
                "Не удалось запланировать подключение (RejectedExecutionException).",
            ),
            rejected,
        )
        assertTrue(retry is DesktopAutoConnectCoordinator.Result.Blocked)
        assertFalse(retry is DesktopAutoConnectCoordinator.Result.AlreadyRunning)
        coordinator.close()
    }

    @Test
    fun `fallback disabled returns cleaned startup failure immediately`() {
        val coordinator = DesktopAutoConnectCoordinator()
        val starts = mutableListOf<String>()
        try {
            val result = coordinator.connect(
                priority = listOf("WARP", "OPERA"),
                eligible = { true },
                allowFallback = false,
                start = { engine ->
                    starts += engine
                    CompletableFuture.completedFuture(
                        DesktopEngineStartOutcome.Failed(cleanupComplete = true, message = "engine failed"),
                    )
                },
            ).get(5, TimeUnit.SECONDS)

            assertEquals(listOf("WARP"), starts)
            assertEquals(DesktopAutoConnectCoordinator.Result.Exhausted("engine failed", true), result)
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun `unavailable WARP guidance respects manual engine and auto eligibility`() {
        val unavailable = "Helper unavailable"

        assertEquals(
            DesktopAutoConnectCoordinator.NO_CONFIGURED_ENGINE,
            DesktopAutoConnectCoordinator.noEligibleEngineMessage(listOf("WARP"), "OPERA", false, unavailable),
        )
        assertEquals(
            DesktopAutoConnectCoordinator.NO_CONFIGURED_ENGINE,
            DesktopAutoConnectCoordinator.noEligibleEngineMessage(listOf("OPERA"), null, false, unavailable),
        )
        assertEquals(
            DesktopAutoConnectCoordinator.NO_CONFIGURED_ENGINE,
            DesktopAutoConnectCoordinator.noEligibleEngineMessage(listOf("WARP"), null, true, unavailable),
        )
        assertTrue(
            DesktopAutoConnectCoordinator.noEligibleEngineMessage(listOf("WARP"), null, false, unavailable)
                .contains(unavailable),
        )
    }
}
