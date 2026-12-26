package ru.ozero.desktop.vpn.core

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.warp.warpStartupFailureOutcome
import ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException

class DesktopAutoConnectCoordinatorTest {
    @Test
    fun `stale cancellation future cannot cancel a replacement selection`() {
        val coordinator = DesktopAutoConnectCoordinator()
        val entered = CountDownLatch(1)
        val release = CompletableFuture<DesktopEngineStartOutcome>()
        try {
            val first = coordinator.connect(
                priority = listOf("WARP"), eligible = { true }, allowFallback = false,
                start = { CompletableFuture.completedFuture(DesktopEngineStartOutcome.Started) },
            )
            first.get(5, TimeUnit.SECONDS)
            val second = coordinator.connect(
                priority = listOf("WARP"), eligible = { true }, allowFallback = false,
                start = {
                    entered.countDown()
                    release
                },
                cancelEngine = { true },
            )
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertFalse(coordinator.cancel(first))
            assertTrue(coordinator.cancel(second))
            assertFalse(coordinator.cancel(second))
            release.complete(DesktopEngineStartOutcome.Cancelled)
            assertEquals(DesktopAutoConnectCoordinator.Result.Cancelled, second.get(5, TimeUnit.SECONDS))
        } finally {
            release.complete(DesktopEngineStartOutcome.Cancelled)
            coordinator.close()
        }
    }

    @Test
    fun `shutdown cancels the current attempt and rejects subsequent connections`() {
        val coordinator = DesktopAutoConnectCoordinator()
        val started = CountDownLatch(1)
        val outcome = CompletableFuture<DesktopEngineStartOutcome>()
        try {
            val attempt = coordinator.connect(
                priority = listOf("WARP", "SINGBOX"),
                eligible = { true },
                allowFallback = true,
                start = {
                    started.countDown()
                    outcome
                },
                cancelEngine = { true },
            )
            assertTrue(started.await(2, TimeUnit.SECONDS))
            coordinator.beginShutdown()
            outcome.complete(DesktopEngineStartOutcome.Cancelled)
            assertEquals(DesktopAutoConnectCoordinator.Result.Cancelled, attempt.get(2, TimeUnit.SECONDS))
            val next = coordinator.connect(
                priority = listOf("SINGBOX"),
                eligible = { true },
                allowFallback = false,
                start = { error("Connection must not start after shutdown") },
            )
            assertEquals(DesktopAutoConnectCoordinator.Result.Cancelled, next.get(2, TimeUnit.SECONDS))
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun `wrapped WARP handshake failure advances to an eligible engine only after cleanup`() {
        val failure = LinuxHelperBrokerException(
            "The network helper could not complete the request",
            IllegalStateException("The WARP peer did not complete a handshake"),
        )
        val coordinator = DesktopAutoConnectCoordinator()
        try {
            for (cleaned in listOf(false, true)) {
                val attempted = mutableListOf<String>()
                val outcome = warpStartupFailureOutcome(cleaned, "Handshake failed", failure)
                val result = coordinator.connect(
                    priority = listOf("WARP", "URNETWORK", "SINGBOX"),
                    eligible = { it != "URNETWORK" },
                    allowFallback = true,
                    start = { engine ->
                        attempted += engine
                        CompletableFuture.completedFuture(
                            if (engine == "WARP") outcome else DesktopEngineStartOutcome.Started,
                        )
                    },
                ).get(2, TimeUnit.SECONDS)

                if (cleaned) {
                    assertEquals(listOf("WARP", "SINGBOX"), attempted)
                    assertEquals(DesktopAutoConnectCoordinator.Result.Connected("SINGBOX"), result)
                } else {
                    assertEquals(listOf("WARP"), attempted)
                    assertEquals(DesktopAutoConnectCoordinator.Result.Blocked("WARP", outcome.message), result)
                }
            }
        } finally {
            coordinator.close()
        }
    }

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
    fun `auto stops before trying another engine for a system-wide block`() {
        val coordinator = DesktopAutoConnectCoordinator()
        try {
            val codes = listOf(
                "ROUTE_CONFLICT", "ROUTING_POLICY_UNVERIFIED", "RESOLVER_UNAVAILABLE", "RESOLVER_ACCESS_DENIED",
            )
            for (code in codes) {
                val attempted = mutableListOf<String>()
                val result = coordinator.connect(
                    priority = listOf("WARP", "SINGBOX"),
                    eligible = { true },
                    allowFallback = true,
                    start = { engine ->
                        attempted += engine
                        CompletableFuture.completedFuture(
                            DesktopEngineStartOutcome.Failed(
                                cleanupComplete = true,
                                message = "system-wide block",
                                errorCode = code,
                            ),
                        )
                    },
                ).join()

                assertEquals(listOf("WARP"), attempted)
                assertEquals(DesktopAutoConnectCoordinator.Result.Blocked("WARP", "system-wide block"), result)
            }
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun `no eligible engine reports what to configure without starting anything`() {
        val coordinator = DesktopAutoConnectCoordinator()
        val attempted = mutableListOf<String>()
        try {
            val result = coordinator.connect(
                priority = listOf("WARP", "OPERA"),
                eligible = { false },
                allowFallback = true,
                start = { engine ->
                    attempted += engine
                    CompletableFuture.completedFuture(DesktopEngineStartOutcome.Started)
                },
            ).join()

            assertEquals(emptyList<String>(), attempted)
            assertEquals(
                DesktopAutoConnectCoordinator.Result.Exhausted(
                    "Нет настроенного протокола. Настройте его в настройках или импортируйте профиль.",
                ),
                result,
            )
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun `no eligible engine preserves the runtime unavailability reason`() {
        val coordinator = DesktopAutoConnectCoordinator()
        try {
            val result = coordinator.connect(
                priority = listOf("WARP"),
                eligible = { false },
                allowFallback = true,
                noEligibleEngineMessage = "Установите системный компонент Ozero.",
                start = { CompletableFuture.completedFuture(DesktopEngineStartOutcome.Started) },
            ).join()

            assertEquals(
                DesktopAutoConnectCoordinator.Result.Exhausted("Установите системный компонент Ozero."),
                result,
            )
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun `auto failure identifies unavailable WARP runtime instead of missing configuration`() {
        assertEquals(
            "WARP сейчас недоступен: Установите пакет Ozero с сетевым помощником.",
            DesktopAutoConnectCoordinator.noEligibleEngineMessage(
                priority = listOf("WARP", "SINGBOX"),
                manualEngineId = null,
                warpCanConnect = false,
                warpUnavailableReason = "Установите пакет Ozero с сетевым помощником",
            ),
        )
        assertEquals(
            "WARP сейчас недоступен: Установите пакет Ozero.",
            DesktopAutoConnectCoordinator.noEligibleEngineMessage(
                listOf("WARP"), null, false, "Установите пакет Ozero."
            ),
        )
        assertEquals(
            DesktopAutoConnectCoordinator.NO_CONFIGURED_ENGINE,
            DesktopAutoConnectCoordinator.noEligibleEngineMessage(
                priority = listOf("SINGBOX"),
                manualEngineId = "SINGBOX",
                warpCanConnect = false,
                warpUnavailableReason = "Установите пакет Ozero",
            ),
        )
    }

    @Test
    fun `supported unconfigured WARP reaches startup after priority resolution`() {
        val coordinator = DesktopAutoConnectCoordinator()
        val attempted = mutableListOf<String>()
        var registrationStarted = false
        val hasWarpProfile = false
        val warpRuntimeSupported = true
        try {
            val result = coordinator.connect(
                priority = listOf("SINGBOX", "WARP", "FPTN"),
                eligible = { engine ->
                    when (engine) {
                        "WARP" -> warpRuntimeSupported
                        "SINGBOX", "FPTN" -> false
                        else -> false
                    }
                },
                allowFallback = true,
                start = { engine ->
                    attempted += engine
                    if (engine == "WARP" && !hasWarpProfile) registrationStarted = true
                    CompletableFuture.completedFuture(DesktopEngineStartOutcome.Started)
                },
            ).join()

            assertEquals(listOf("WARP"), attempted)
            assertTrue(registrationStarted)
            assertEquals(DesktopAutoConnectCoordinator.Result.Connected("WARP"), result)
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
            assertEquals(DesktopAutoConnectCoordinator.Result.Exhausted("profile failed", true), result)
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
                    "Результат запуска неизвестен, очистка не подтверждена (IllegalStateException).",
                ),
                result,
            )
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun `cancel before engine selection does not start or cancel an engine`() {
        val worker = Executors.newSingleThreadExecutor()
        val coordinator = DesktopAutoConnectCoordinator(worker)
        val eligibilityEntered = CountDownLatch(1)
        val continueEligibility = CountDownLatch(1)
        val attempted = mutableListOf<String>()
        val cancelled = mutableListOf<String>()
        try {
            val result = coordinator.connect(
                priority = listOf("WARP", "FPTN"),
                eligible = {
                    eligibilityEntered.countDown()
                    continueEligibility.await(5, TimeUnit.SECONDS)
                },
                allowFallback = true,
                start = { engine ->
                    attempted += engine
                    CompletableFuture.completedFuture(DesktopEngineStartOutcome.Started)
                },
                cancelEngine = cancelled::add,
            )

            assertTrue(eligibilityEntered.await(5, TimeUnit.SECONDS))
            assertTrue(coordinator.cancel())
            assertFalse(result.isDone)
            continueEligibility.countDown()
            worker.submit {}.get(5, TimeUnit.SECONDS)

            assertEquals(emptyList<String>(), attempted)
            assertEquals(emptyList<String>(), cancelled)
            assertEquals(DesktopAutoConnectCoordinator.Result.Cancelled, result.join())
        } finally {
            continueEligibility.countDown()
            coordinator.close()
        }
    }

    @Test
    fun `callback failure does not mask a started engine`() {
        val worker = Executors.newSingleThreadExecutor()
        val coordinator = DesktopAutoConnectCoordinator(worker)
        val startEntered = CountDownLatch(1)
        val pendingStart = CompletableFuture<DesktopEngineStartOutcome>()
        val attempted = mutableListOf<String>()
        val cancelled = mutableListOf<String>()
        try {
            val result = coordinator.connect(
                priority = listOf("WARP", "FPTN"),
                eligible = { true },
                allowFallback = true,
                start = { engine ->
                    attempted += engine
                    startEntered.countDown()
                    pendingStart
                },
                cancelEngine = { engine ->
                    cancelled += engine
                    throw IllegalStateException("cancellation callback failed")
                },
            )

            assertTrue(startEntered.await(5, TimeUnit.SECONDS))
            assertFalse(coordinator.cancel())
            assertFalse(result.isDone)
            pendingStart.complete(DesktopEngineStartOutcome.Started)
            worker.submit {}.get(5, TimeUnit.SECONDS)

            assertEquals(listOf("WARP"), attempted)
            assertEquals(listOf("WARP"), cancelled)
            assertEquals(DesktopAutoConnectCoordinator.Result.Connected("WARP"), result.join())
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun `accepted cancel waits for engine cleanup before completing cancelled`() {
        val worker = Executors.newSingleThreadExecutor()
        val coordinator = DesktopAutoConnectCoordinator(worker)
        val startEntered = CountDownLatch(1)
        val pendingStart = CompletableFuture<DesktopEngineStartOutcome>()
        val attempted = mutableListOf<String>()
        val cancelled = mutableListOf<String>()
        try {
            val result = coordinator.connect(
                priority = listOf("WARP", "FPTN"),
                eligible = { true },
                allowFallback = true,
                start = { engine ->
                    attempted += engine
                    startEntered.countDown()
                    pendingStart
                },
                cancelEngine = { engine ->
                    cancelled += engine
                    true
                },
            )

            assertTrue(startEntered.await(5, TimeUnit.SECONDS))
            assertTrue(coordinator.cancel())
            assertFalse(result.isDone)
            pendingStart.complete(
                DesktopEngineStartOutcome.Failed(cleanupComplete = true, message = "startup stopped"),
            )
            worker.submit {}.get(5, TimeUnit.SECONDS)

            assertEquals(listOf("WARP"), attempted)
            assertEquals(listOf("WARP"), cancelled)
            assertEquals(DesktopAutoConnectCoordinator.Result.Cancelled, result.join())
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun `engine cancellation outcome completes as cancelled without fallback`() {
        val coordinator = DesktopAutoConnectCoordinator()
        val attempted = mutableListOf<String>()
        try {
            val result = coordinator.connect(
                priority = listOf("WARP", "FPTN"),
                eligible = { true },
                allowFallback = true,
                start = { engine ->
                    attempted += engine
                    CompletableFuture.completedFuture(DesktopEngineStartOutcome.Cancelled)
                },
            ).join()

            assertEquals(listOf("WARP"), attempted)
            assertEquals(DesktopAutoConnectCoordinator.Result.Cancelled, result)
        } finally {
            coordinator.close()
        }
    }
}
