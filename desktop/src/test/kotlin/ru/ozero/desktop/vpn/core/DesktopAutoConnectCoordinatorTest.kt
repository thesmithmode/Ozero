package ru.ozero.desktop.vpn.core

import java.util.concurrent.CompletableFuture
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class DesktopAutoConnectCoordinatorTest {
    @Test
    fun `auto advances in persisted order after cleaned up failure`() {
        val coordinator = DesktopAutoConnectCoordinator()
        val attempted = mutableListOf<String>()
        try {
            val result = coordinator.connect(
                priority = listOf("WARP", "SINGBOX", "FPTN"),
                eligible = { it != "SINGBOX" },
                allowFallback = true,
                start = { engine ->
                    attempted += engine
                    CompletableFuture.completedFuture(
                        if (engine == "WARP") {
                            DesktopEngineStartOutcome.Failed(cleanupComplete = true, message = "warp failed")
                        } else {
                            DesktopEngineStartOutcome.Started
                        },
                    )
                },
            ).join()

            assertEquals(listOf("WARP", "FPTN"), attempted)
            assertEquals(DesktopAutoConnectCoordinator.Result.Connected("FPTN"), result)
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun `auto stops after failure with incomplete cleanup`() {
        val coordinator = DesktopAutoConnectCoordinator()
        val attempted = mutableListOf<String>()
        try {
            val result = coordinator.connect(
                priority = listOf("WARP", "SINGBOX"),
                eligible = { true },
                allowFallback = true,
                start = { engine ->
                    attempted += engine
                    CompletableFuture.completedFuture(
                        DesktopEngineStartOutcome.Failed(cleanupComplete = false, message = "cleanup pending"),
                    )
                },
            ).join()

            assertEquals(listOf("WARP"), attempted)
            assertEquals(DesktopAutoConnectCoordinator.Result.Blocked("WARP", "cleanup pending"), result)
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun `manual selection never falls back`() {
        val coordinator = DesktopAutoConnectCoordinator()
        val attempted = mutableListOf<String>()
        try {
            val result = coordinator.connect(
                priority = listOf("SINGBOX", "FPTN"),
                eligible = { true },
                allowFallback = false,
                start = { engine ->
                    attempted += engine
                    CompletableFuture.completedFuture(
                        DesktopEngineStartOutcome.Failed(cleanupComplete = true, message = "profile failed"),
                    )
                },
            ).join()

            assertEquals(listOf("SINGBOX"), attempted)
            assertEquals(DesktopAutoConnectCoordinator.Result.Exhausted("profile failed"), result)
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun `auto stops when startup disposition is unknown`() {
        val coordinator = DesktopAutoConnectCoordinator()
        val attempted = mutableListOf<String>()
        try {
            val result = coordinator.connect(
                priority = listOf("WARP", "SINGBOX"),
                eligible = { true },
                allowFallback = true,
                start = { engine ->
                    attempted += engine
                    if (engine == "WARP") {
                        CompletableFuture.failedFuture(IllegalStateException("private runtime detail"))
                    } else {
                        CompletableFuture.completedFuture(DesktopEngineStartOutcome.Started)
                    }
                },
            ).join()

            assertEquals(listOf("WARP"), attempted)
            assertEquals(
                DesktopAutoConnectCoordinator.Result.Blocked(
                    "WARP",
                    "The startup result is unknown; cleanup could not be confirmed (IllegalStateException).",
                ),
                result,
            )
        } finally {
            coordinator.close()
        }
    }
}
