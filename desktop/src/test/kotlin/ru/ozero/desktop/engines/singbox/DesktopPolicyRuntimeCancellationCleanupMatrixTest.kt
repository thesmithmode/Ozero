package ru.ozero.desktop.engines.singbox

import java.nio.file.Files
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController

class DesktopPolicyRuntimeCancellationCleanupMatrixTest {
    @ParameterizedTest
    @ValueSource(ints = [-1, 0, 1])
    fun `cancellation before runner creation reports whether created targets were cleaned`(
        failingTargetIndex: Int,
    ) {
        val directory = Files.createTempDirectory("ozero-policy-runtime-cancel-factory-")
        val events = mutableListOf<String>()
        val factoryEntered = CountDownLatch(1)
        val finishFactory = CountDownLatch(1)
        val runnerCreations = AtomicInteger()
        val firstTarget = DesktopPolicyRuntimeTestTarget(
            "masque",
            24001,
            events,
            failFirstClose = failingTargetIndex == 0,
        )
        val secondTarget = DesktopPolicyRuntimeTestTarget(
            "opera",
            24002,
            events,
            failFirstClose = failingTargetIndex == 1,
        )
        val runtime = DesktopPolicyRuntime(
            policyStore = DesktopRoutingPolicyStore(directory.resolve("routing.json")),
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
            )

            assertTrue(factoryEntered.await(5, TimeUnit.SECONDS))
            assertTrue(runtime.cancelConnect())
            finishFactory.countDown()

            val outcome = attempt.get(5, TimeUnit.SECONDS)
            assertEquals(0, runnerCreations.get())
            assertEquals(1, firstTarget.closeCount.get())
            assertEquals(1, secondTarget.closeCount.get())
            assertTrue(events.indexOf("target:opera") < events.indexOf("target:masque"))

            if (failingTargetIndex >= 0) {
                val failed = outcome as? DesktopProxyConnection.StartOutcome.Failed
                assertTrue(failed != null)
                assertFalse(failed?.cleanupComplete ?: true)
                assertTrue(failed?.failure is CancellationException)
                assertEquals(DesktopVpnController.State.FAILED, runtime.snapshot().state)
                assertEquals("masque", runtime.snapshot().engineId)
                assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
                assertEquals(if (failingTargetIndex == 0) 2 else 1, firstTarget.closeCount.get())
                assertEquals(if (failingTargetIndex == 1) 2 else 1, secondTarget.closeCount.get())
                assertEquals(DesktopVpnController.State.STOPPED, runtime.snapshot().state)
            } else {
                assertEquals(DesktopProxyConnection.StartOutcome.Cancelled, outcome)
                assertEquals(DesktopVpnController.State.STOPPED, runtime.snapshot().state)
                assertFalse(runtime.snapshot().operationPending)
                assertNull(runtime.snapshot().engineId)
                assertNull(runtime.snapshot().errorMessage)
            }
        } finally {
            finishFactory.countDown()
            runtime.close()
            deleteDesktopPolicyRuntimeTree(directory)
        }
    }
}
