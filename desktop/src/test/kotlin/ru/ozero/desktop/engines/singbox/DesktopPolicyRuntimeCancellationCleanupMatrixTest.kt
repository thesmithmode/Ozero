package ru.ozero.desktop.engines.singbox

import java.nio.file.Files
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.desktopPolicyTestStore
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController

class DesktopPolicyRuntimeCancellationCleanupMatrixTest {
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `closing during target preparation cancels startup and waits for cleanup`(abandonObserver: Boolean) {
        val directory = Files.createTempDirectory("ozero-policy-runtime-close-")
        val entered = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val events = mutableListOf<String>()
        val target = DesktopPolicyRuntimeTestTarget("masque", 24001, events)
        val runtime = DesktopPolicyRuntime(
            policyStore = desktopPolicyTestStore(directory.resolve("routing.json")),
            runnerFactory = { desktopPolicyRuntimeFakeRunner(directory, events) },
        )
        try {
            val attempt = runtime.startTargets(
                targets = emptyList(),
                bypassLan = false,
                targetFactories = listOf(
                    PolicyTunTargetFactory("masque") {
                        entered.countDown()
                        try {
                            check(release.await(5, TimeUnit.SECONDS))
                        } catch (_: InterruptedException) {
                            interrupted.countDown()
                            check(release.await(5, TimeUnit.SECONDS))
                        }
                        target
                    },
                ),
            )
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            if (abandonObserver) assertTrue(attempt.cancel(false))
            val closing = CompletableFuture.supplyAsync { runtime.stopAndClose(5) }
            assertTrue(interrupted.await(5, TimeUnit.SECONDS))
            release.countDown()
            assertTrue(closing.get(5, TimeUnit.SECONDS))
            if (abandonObserver) {
                assertTrue(attempt.isCancelled)
            } else {
                assertEquals(DesktopProxyConnection.StartOutcome.Cancelled, attempt.get(5, TimeUnit.SECONDS))
            }
            assertEquals(1, target.closeCount.get())
            assertTrue(runtime.stopAndClose())
        } finally {
            release.countDown()
            runtime.close()
            deleteDesktopPolicyRuntimeTree(directory)
        }
    }

    @ParameterizedTest
    @CsvSource("false, false", "true, false", "false, true", "true, true")
    fun `cancellation before runner creation reports whether created targets were cleaned`(
        failFirst: Boolean,
        failSecond: Boolean,
    ) {
        val directory = Files.createTempDirectory("ozero-policy-runtime-cancel-factory-")
        val events = mutableListOf<String>()
        val factoryEntered = CountDownLatch(1)
        val finishFactory = CountDownLatch(1)
        val runnerCreations = AtomicInteger()
        val confirmedCleanup = AtomicInteger()
        val firstTarget = DesktopPolicyRuntimeTestTarget(
            "masque",
            24001,
            events,
            failFirstClose = failFirst,
        )
        val secondTarget = DesktopPolicyRuntimeTestTarget(
            "opera",
            24002,
            events,
            failFirstClose = failSecond,
        )
        val runtime = DesktopPolicyRuntime(
            policyStore = desktopPolicyTestStore(directory.resolve("routing.json")),
            runnerFactory = {
                runnerCreations.incrementAndGet()
                desktopPolicyRuntimeFakeRunner(directory, events)
            },
        )

        try {
            val attempt = runtime.startTargets(
                targets = emptyList(),
                bypassLan = false,
                targetFactories = listOf(
                    PolicyTunTargetFactory("masque") { firstTarget },
                    PolicyTunTargetFactory("opera") {
                        factoryEntered.countDown()
                        try {
                            check(finishFactory.await(5, TimeUnit.SECONDS))
                        } catch (_: InterruptedException) {
                            check(finishFactory.await(5, TimeUnit.SECONDS))
                        }
                        secondTarget
                    },
                ),
                activeEngineId = "masque",
                onCancelledCleanup = {
                    assertEquals(1, firstTarget.closeCount.get())
                    assertEquals(1, secondTarget.closeCount.get())
                    confirmedCleanup.incrementAndGet()
                },
            )

            assertTrue(factoryEntered.await(5, TimeUnit.SECONDS))
            assertTrue(runtime.cancelConnect())
            finishFactory.countDown()

            val outcome = attempt.get(5, TimeUnit.SECONDS)
            assertEquals(0, runnerCreations.get())
            assertEquals(if (!failFirst && !failSecond) 1 else 0, confirmedCleanup.get())
            assertEquals(1, firstTarget.closeCount.get())
            assertEquals(1, secondTarget.closeCount.get())
            assertTrue(events.indexOf("target:opera") < events.indexOf("target:masque"))

            assertCancellationOutcome(runtime, outcome, failFirst, failSecond, firstTarget, secondTarget)
        } finally {
            finishFactory.countDown()
            runtime.close()
            deleteDesktopPolicyRuntimeTree(directory)
        }
    }

    private fun assertCancellationOutcome(
        runtime: DesktopPolicyRuntime,
        outcome: DesktopProxyConnection.StartOutcome,
        failFirst: Boolean,
        failSecond: Boolean,
        firstTarget: DesktopPolicyRuntimeTestTarget,
        secondTarget: DesktopPolicyRuntimeTestTarget,
    ) {
        if (failFirst || failSecond) {
            val failed = outcome as? DesktopProxyConnection.StartOutcome.Failed
            assertTrue(failed != null)
            assertFalse(failed?.cleanupComplete ?: true)
            assertTrue(failed?.failure is CancellationException)
            assertEquals(DesktopVpnController.State.FAILED, runtime.snapshot().state)
            assertEquals("masque", runtime.snapshot().engineId)
            assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
            assertEquals(if (failFirst) 2 else 1, firstTarget.closeCount.get())
            assertEquals(if (failSecond) 2 else 1, secondTarget.closeCount.get())
            assertEquals(DesktopVpnController.State.STOPPED, runtime.snapshot().state)
        } else {
            assertEquals(DesktopProxyConnection.StartOutcome.Cancelled, outcome)
            assertEquals(DesktopVpnController.State.STOPPED, runtime.snapshot().state)
            assertFalse(runtime.snapshot().operationPending)
            assertNull(runtime.snapshot().engineId)
            assertNull(runtime.snapshot().errorMessage)
        }
    }
}
