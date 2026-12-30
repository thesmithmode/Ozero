package ru.ozero.desktop.vpn.core

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopAutoSelectionValidityTest {
    @Test
    fun `only a current manual owner can receive a stale input failure`() {
        for (scenario in listOf("manual", "cancel", "engine", "auto")) {
            val coordinator = DesktopAutoConnectCoordinator()
            val entered = CountDownLatch(1)
            val outcome = CompletableFuture<DesktopEngineStartOutcome>()
            val recorded = mutableListOf<String>()
            val attempted = mutableListOf<String>()
            val current = AtomicBoolean(true)
            val sameOwner = AtomicBoolean(true)
            try {
                val result = coordinator.connect(
                    priority = listOf("OPERA", "WARP"), eligible = { true },
                    allowFallback = scenario == "auto", selectionCurrent = current::get,
                    retainStaleFailure = { _, failure ->
                        scenario != "auto" &&
                            sameOwner.get() &&
                            failure.reason == DesktopEngineStartOutcome.FailureReason.INPUT_CHANGED
                    },
                    onOutcome = { engine, _ -> recorded += engine },
                    start = { engine ->
                        attempted += engine
                        entered.countDown()
                        outcome
                    },
                    cancelEngine = { true },
                )
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                current.set(false)
                if (scenario == "engine") sameOwner.set(false)
                if (scenario == "cancel") assertTrue(coordinator.cancel(result))
                outcome.complete(
                    DesktopEngineStartOutcome.Failed(
                        true, "changed", reason = DesktopEngineStartOutcome.FailureReason.INPUT_CHANGED,
                    ),
                )
                assertEquals(
                    if (scenario == "manual") {
                        DesktopAutoConnectCoordinator.Result.Exhausted("changed", true)
                    } else {
                        DesktopAutoConnectCoordinator.Result.Cancelled
                    },
                    result.get(2, TimeUnit.SECONDS),
                )
                assertEquals(listOf("OPERA"), attempted)
                assertEquals(emptyList<String>(), recorded)
            } finally {
                outcome.complete(DesktopEngineStartOutcome.Cancelled)
                coordinator.close()
            }
        }
    }

    @Test
    fun `changed selection cannot advance after a cleaned failure`() {
        val coordinator = DesktopAutoConnectCoordinator()
        val valid = AtomicBoolean(true)
        val entered = CountDownLatch(1)
        val outcome = CompletableFuture<DesktopEngineStartOutcome>()
        val attempted = mutableListOf<String>()
        val recorded = mutableListOf<String>()
        try {
            val result = coordinator.connect(
                priority = listOf("WARP", "SINGBOX"), eligible = { true }, allowFallback = true,
                selectionCurrent = valid::get,
                onOutcome = { engine, _ -> recorded += engine },
                start = { engine ->
                    attempted += engine
                    entered.countDown()
                    outcome
                },
            )
            entered.await(2, TimeUnit.SECONDS)
            valid.set(false)
            outcome.complete(DesktopEngineStartOutcome.Failed(true, "offline"))
            assertEquals(DesktopAutoConnectCoordinator.Result.Cancelled, result.get(2, TimeUnit.SECONDS))
            assertEquals(listOf("WARP"), attempted)
            assertEquals(emptyList<String>(), recorded)
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun `stale successful start is not reported as the current selection`() {
        val coordinator = DesktopAutoConnectCoordinator()
        val valid = AtomicBoolean(true)
        val entered = CountDownLatch(1)
        val outcome = CompletableFuture<DesktopEngineStartOutcome>()
        val recorded = mutableListOf<String>()
        try {
            val result = coordinator.connect(
                priority = listOf("WARP", "SINGBOX"), eligible = { true }, allowFallback = true,
                selectionCurrent = valid::get,
                onOutcome = { engine, _ -> recorded += engine },
                start = {
                    entered.countDown()
                    outcome
                },
            )
            entered.await(2, TimeUnit.SECONDS)
            valid.set(false)
            outcome.complete(DesktopEngineStartOutcome.Started)
            assertEquals(
                DesktopAutoConnectCoordinator.Result.Blocked(
                    "WARP", "Протокол не запустился: состояние сеанса изменилось.",
                ),
                result.get(2, TimeUnit.SECONDS),
            )
            assertEquals(emptyList<String>(), recorded)
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun `only cleaned retryable failures and current success are recorded`() {
        val coordinator = DesktopAutoConnectCoordinator()
        val recorded = mutableListOf<Pair<String, DesktopEngineStartOutcome>>()
        try {
            val result = coordinator.connect(
                priority = listOf("WARP", "SINGBOX"), eligible = { true }, allowFallback = true,
                onOutcome = { engine, outcome -> recorded += engine to outcome },
                start = { engine ->
                    CompletableFuture.completedFuture(
                        if (engine == "WARP") {
                            DesktopEngineStartOutcome.Failed(true, "offline")
                        } else {
                            DesktopEngineStartOutcome.Started
                        },
                    )
                },
            ).get(2, TimeUnit.SECONDS)
            assertEquals(DesktopAutoConnectCoordinator.Result.Connected("SINGBOX"), result)
            assertEquals(listOf("WARP", "SINGBOX"), recorded.map { it.first })
        } finally {
            coordinator.close()
        }
    }
}
