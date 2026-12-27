package ru.ozero.desktop.engines.singbox

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.desktopPolicyTestStore
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController

class DesktopPolicyRuntimeTest {
    @Test
    fun `trailing runner factory starts the classifier and route reset runs only on disconnect`() {
        val directory = Files.createTempDirectory("ozero-runner-factory-")
        val events = mutableListOf<String>()
        val target = DesktopPolicyRuntimeTestTarget("masque", 24001, events)
        val runtime = DesktopPolicyRuntime(
            desktopPolicyTestStore(directory.resolve("routing.json")),
            resetRouteEvents = { events += "reset" },
        ) {
            events += "factory"
            desktopPolicyRuntimeFakeRunner(directory, events)
        }
        try {
            val result = runtime.startTargets(listOf(target), false).get(5, TimeUnit.SECONDS)
            assertEquals(DesktopProxyConnection.StartOutcome.Started, result)
            assertEquals(1, events.count { it == "factory" })
            assertFalse("reset" in events)
            assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
            assertEquals(1, events.count { it == "reset" })
        } finally {
            runtime.close()
            deleteDesktopPolicyRuntimeTree(directory)
        }
    }

    @Test
    fun `route startup and cleanup failures preserve the primary diagnostic through the runtime snapshot`() {
        val directory = Files.createTempDirectory("ozero-policy-runtime-route-diagnostics-")
        val events = mutableListOf<String>()
        val rootCause = IllegalArgumentException("cause token=cause-secret")
        val routeFailure = IllegalStateException("route password=route-secret", rootCause)
        val cleanupFailure = IllegalStateException("cleanup path=/private/runtime")
        val cleanupAttempts = AtomicInteger()
        val runtime = DesktopPolicyRuntime(
            policyStore = desktopPolicyTestStore(directory.resolve("routing.json")),
            runnerFactory = {
                SingboxPolicyTunRunner(
                    process = DesktopPolicyRuntimeFakeProcess(events),
                    deviceFactory = PolicyTunDeviceLeaseFactory {
                        AutoCloseable {
                            if (cleanupAttempts.incrementAndGet() == 1) throw cleanupFailure
                        }
                    },
                    routeFactory = PolicyTunRouteLeaseFactory { _, _ -> throw routeFailure },
                    privateDataDirectory = directory,
                    interfaceProbe = PolicyTunInterfaceProbe { true },
                    pollIntervalMillis = 1,
                )
            },
        )
        val target = DesktopPolicyRuntimeTestTarget("masque", 24001, events)

        try {
            val outcome = runtime.startTargets(
                targets = listOf(target),
                bypassLan = false,
                activeEngineId = "masque",
            ).get(5, TimeUnit.SECONDS)
            val failed = outcome as? DesktopProxyConnection.StartOutcome.Failed
            val snapshot = runtime.snapshot()

            assertTrue(failed != null)
            assertSame(routeFailure, failed?.failure)
            assertFalse(failed?.cleanupComplete ?: true)
            assertSame(routeFailure, snapshot.diagnosticFailure)
            assertSame(rootCause, snapshot.diagnosticFailure?.cause)
            assertTrue(snapshot.diagnosticFailure?.suppressed?.contains(cleanupFailure) == true)
            assertFalse(snapshot.errorMessage.isNullOrBlank())
            assertFalse(snapshot.errorMessage.orEmpty().contains("route-secret"))
            assertFalse(snapshot.errorMessage.orEmpty().contains("cause-secret"))
            assertFalse(snapshot.errorMessage.orEmpty().contains("/private/runtime"))

            assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
            assertSame(routeFailure, runtime.snapshot().diagnosticFailure)
            assertEquals(1, target.closeCount.get())
        } finally {
            runtime.close()
            deleteDesktopPolicyRuntimeTree(directory)
        }
    }

    @Test
    fun `route stop failure remains diagnostic while user-facing cleanup error is sanitized`() {
        val directory = Files.createTempDirectory("ozero-policy-runtime-stop-diagnostics-")
        val events = mutableListOf<String>()
        val stopCause = IllegalArgumentException("adapter secret=adapter-secret")
        val stopFailure = IllegalStateException("route cleanup path=/private/routes", stopCause)
        val cleanupAttempts = AtomicInteger()
        val routeResets = AtomicInteger()
        val runtime = DesktopPolicyRuntime(
            policyStore = desktopPolicyTestStore(directory.resolve("routing.json")),
            resetRouteEvents = { routeResets.incrementAndGet() },
            runnerFactory = {
                SingboxPolicyTunRunner(
                    process = DesktopPolicyRuntimeFakeProcess(events),
                    deviceFactory = PolicyTunDeviceLeaseFactory {
                        AutoCloseable { events += "device:close" }
                    },
                    routeFactory = PolicyTunRouteLeaseFactory { _, _ ->
                        AutoCloseable {
                            events += "routes:close"
                            if (cleanupAttempts.incrementAndGet() == 1) throw stopFailure
                        }
                    },
                    privateDataDirectory = directory,
                    interfaceProbe = PolicyTunInterfaceProbe { true },
                    pollIntervalMillis = 1,
                )
            },
        )
        val target = DesktopPolicyRuntimeTestTarget("masque", 24001, events)

        try {
            assertEquals(
                DesktopProxyConnection.StartOutcome.Started,
                runtime.startTargets(
                    targets = listOf(target),
                    bypassLan = false,
                    activeEngineId = "masque",
                ).get(5, TimeUnit.SECONDS),
            )
            assertFalse(runtime.disconnect().get(5, TimeUnit.SECONDS))
            assertEquals(0, routeResets.get())

            val snapshot = runtime.snapshot()
            assertSame(stopFailure, snapshot.diagnosticFailure)
            assertSame(stopCause, snapshot.diagnosticFailure?.cause)
            assertEquals(
                "Не удалось выполнить операцию VPN. " +
                    "Подробности и причина ошибки доступны в журнале.",
                snapshot.errorMessage,
            )
            assertFalse(snapshot.errorMessage.orEmpty().contains("/private/routes"))
            assertFalse(snapshot.errorMessage.orEmpty().contains("adapter-secret"))

            assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
            assertEquals(1, routeResets.get())
            assertSame(stopFailure, runtime.snapshot().diagnosticFailure)
        } finally {
            runtime.close()
            deleteDesktopPolicyRuntimeTree(directory)
        }
    }

    @Test
    fun `cancel during runner start cleans routes and target without recording a failure`() {
        val directory = Files.createTempDirectory("ozero-policy-runtime-cancel-test-")
        val events = mutableListOf<String>()
        val runnerEntered = CountDownLatch(1)
        val finishRunnerStart = CountDownLatch(1)
        val process = object : PolicyTunProcess {
            @Volatile private var current: PolicyTunProcess.State = PolicyTunProcess.State.Stopped

            override fun start(configJson: String, privateDataDirectory: Path): PolicyTunProcess.State {
                events += "process:start"
                runnerEntered.countDown()
                try {
                    check(finishRunnerStart.await(5, TimeUnit.SECONDS))
                } catch (_: InterruptedException) {
                    check(finishRunnerStart.await(5, TimeUnit.SECONDS))
                }
                return PolicyTunProcess.State.Running(77).also { current = it }
            }

            override fun state(): PolicyTunProcess.State = current
            override fun exitSignal(): CompletableFuture<Int>? = null
            override fun stop(): PolicyTunProcess.State {
                events += "process:stop"
                current = PolicyTunProcess.State.Stopped
                return current
            }
        }
        val target = DesktopPolicyRuntimeTestTarget("masque", 24001, events)
        val cancelledModes = mutableListOf<Set<String>>()
        val runtime = DesktopPolicyRuntime(
            policyStore = desktopPolicyTestStore(directory.resolve("routing.json")),
            cancelPendingStarts = { cancelledModes += it },
            runnerFactory = {
                SingboxPolicyTunRunner(
                    process = process,
                    deviceFactory = PolicyTunDeviceLeaseFactory {
                        events += "device:create"
                        AutoCloseable { events += "device:close" }
                    },
                    routeFactory = PolicyTunRouteLeaseFactory { _, _ ->
                        events += "routes:activate"
                        AutoCloseable { events += "routes:close" }
                    },
                    privateDataDirectory = directory,
                    interfaceProbe = PolicyTunInterfaceProbe { true },
                    pollIntervalMillis = 1,
                )
            },
        )

        try {
            val attempt = runtime.startTargets(
                targets = listOf(target),
                bypassLan = false,
                activeEngineId = "masque",
            )
            assertTrue(runnerEntered.await(5, TimeUnit.SECONDS))
            assertTrue(runtime.cancelConnect())
            assertEquals(listOf(setOf("singbox-tun", "singbox-run", "routes")), cancelledModes)
            finishRunnerStart.countDown()

            assertEquals(DesktopProxyConnection.StartOutcome.Cancelled, attempt.get(5, TimeUnit.SECONDS))
            val snapshot = runtime.snapshot()
            assertEquals(DesktopVpnController.State.STOPPED, snapshot.state)
            assertFalse(snapshot.operationPending)
            assertEquals(null, snapshot.errorMessage)
            assertEquals(null, snapshot.diagnosticFailure)
            assertNull(snapshot.activeProxyEndpoint)
            assertEquals(1, target.closeCount.get())
            assertTrue(events.indexOf("routes:close") > events.indexOf("routes:activate"))
            assertTrue(events.indexOf("device:close") > events.indexOf("routes:close"))
            assertTrue(events.indexOf("target:masque") > events.indexOf("device:close"))
        } finally {
            finishRunnerStart.countDown()
            runtime.close()
            deleteDesktopPolicyRuntimeTree(directory)
        }
    }

    @Test
    fun `cancel request is rejected before connect and while disconnect is stopping runner`() {
        val directory = Files.createTempDirectory("ozero-policy-runtime-cancel-admission-")
        val events = mutableListOf<String>()
        val stopEntered = CountDownLatch(1)
        val finishStop = CountDownLatch(1)
        val process = object : PolicyTunProcess {
            @Volatile private var current: PolicyTunProcess.State = PolicyTunProcess.State.Stopped

            override fun start(configJson: String, privateDataDirectory: Path): PolicyTunProcess.State =
                PolicyTunProcess.State.Running(99).also { current = it }

            override fun state(): PolicyTunProcess.State = current
            override fun exitSignal(): CompletableFuture<Int>? = null

            override fun stop(): PolicyTunProcess.State {
                stopEntered.countDown()
                check(finishStop.await(5, TimeUnit.SECONDS))
                return PolicyTunProcess.State.Stopped.also { current = it }
            }
        }
        val runtime = DesktopPolicyRuntime(
            policyStore = desktopPolicyTestStore(directory.resolve("routing.json")),
            runnerFactory = {
                SingboxPolicyTunRunner(
                    process = process,
                    deviceFactory = PolicyTunDeviceLeaseFactory { AutoCloseable {} },
                    routeFactory = PolicyTunRouteLeaseFactory { _, _ -> AutoCloseable {} },
                    privateDataDirectory = directory,
                    interfaceProbe = PolicyTunInterfaceProbe { true },
                    pollIntervalMillis = 1,
                )
            },
        )

        try {
            assertFalse(runtime.cancelConnect())
            assertEquals(
                DesktopProxyConnection.StartOutcome.Started,
                runtime.startTargets(
                    targets = listOf(DesktopPolicyRuntimeTestTarget("masque", 24001, events)),
                    bypassLan = false,
                ).get(5, TimeUnit.SECONDS),
            )

            val disconnect = runtime.disconnect()
            assertTrue(stopEntered.await(5, TimeUnit.SECONDS))
            assertEquals(DesktopVpnController.State.STOPPING, runtime.snapshot().state)
            assertTrue(runtime.snapshot().disconnecting)
            assertFalse(runtime.cancelConnect())

            finishStop.countDown()
            assertTrue(disconnect.get(5, TimeUnit.SECONDS))
            assertEquals(DesktopVpnController.State.STOPPED, runtime.snapshot().state)
        } finally {
            finishStop.countDown()
            runtime.close()
            deleteDesktopPolicyRuntimeTree(directory)
        }
    }

    @Test
    fun `empty and overlapping starts are rejected and disconnect cannot race startup`() {
        val directory = Files.createTempDirectory("ozero-policy-runtime-admission-test-")
        val events = mutableListOf<String>()
        val runnerEntered = CountDownLatch(1)
        val finishRunnerStart = CountDownLatch(1)
        val process = object : PolicyTunProcess {
            @Volatile private var current: PolicyTunProcess.State = PolicyTunProcess.State.Stopped

            override fun start(configJson: String, privateDataDirectory: Path): PolicyTunProcess.State {
                runnerEntered.countDown()
                try {
                    check(finishRunnerStart.await(5, TimeUnit.SECONDS))
                } catch (_: InterruptedException) {
                    check(finishRunnerStart.await(5, TimeUnit.SECONDS))
                }
                return PolicyTunProcess.State.Running(88).also { current = it }
            }

            override fun state(): PolicyTunProcess.State = current
            override fun exitSignal(): CompletableFuture<Int>? = null
            override fun stop(): PolicyTunProcess.State {
                events += "process:stop"
                return PolicyTunProcess.State.Stopped.also { current = it }
            }
        }
        val runtime = DesktopPolicyRuntime(
            policyStore = desktopPolicyTestStore(directory.resolve("routing.json")),
            runnerFactory = {
                SingboxPolicyTunRunner(
                    process = process,
                    deviceFactory = PolicyTunDeviceLeaseFactory {
                        AutoCloseable { events += "device:close" }
                    },
                    routeFactory = PolicyTunRouteLeaseFactory { _, _ ->
                        AutoCloseable { events += "routes:close" }
                    },
                    privateDataDirectory = directory,
                    interfaceProbe = PolicyTunInterfaceProbe { true },
                    pollIntervalMillis = 1,
                )
            },
        )
        val target = DesktopPolicyRuntimeTestTarget("masque", 24001, events)

        try {
            assertEquals(
                DesktopProxyConnection.StartOutcome.Rejected,
                runtime.startTargets(emptyList(), bypassLan = false).get(1, TimeUnit.SECONDS),
            )
            val attempt = runtime.startTargets(listOf(target), bypassLan = false)
            assertTrue(runnerEntered.await(5, TimeUnit.SECONDS))
            assertEquals(
                DesktopProxyConnection.StartOutcome.Rejected,
                runtime.startTargets(listOf(target), bypassLan = false).get(1, TimeUnit.SECONDS),
            )
            assertFalse(runtime.disconnect().get(1, TimeUnit.SECONDS))
            assertTrue(runtime.cancelConnect())
            finishRunnerStart.countDown()

            assertEquals(DesktopProxyConnection.StartOutcome.Cancelled, attempt.get(5, TimeUnit.SECONDS))
            assertTrue(runtime.stopAndClose())
            assertEquals(
                DesktopProxyConnection.StartOutcome.Rejected,
                runtime.startTargets(listOf(target), bypassLan = false).get(1, TimeUnit.SECONDS),
            )
            assertEquals(1, target.closeCount.get())
        } finally {
            finishRunnerStart.countDown()
            runtime.close()
            deleteDesktopPolicyRuntimeTree(directory)
        }
    }

    @Test
    fun `failed startup retains only targets that still need cleanup`() {
        val directory = Files.createTempDirectory("ozero-policy-runtime-cleanup-test-")
        val events = mutableListOf<String>()
        val runtime = DesktopPolicyRuntime(desktopPolicyTestStore(directory.resolve("routing.json")))
        val first = DesktopPolicyRuntimeTestTarget("masque", 24001, events)
        val retained = DesktopPolicyRuntimeTestTarget("opera", 24002, events, failFirstClose = true)
        val targetFailure = IllegalStateException("Target startup failed")
        try {
            val result = runtime.startTargets(
                targets = listOf(first, retained),
                bypassLan = false,
                targetFactories = listOf(PolicyTunTargetFactory("fptn") { throw targetFailure }),
            ).get(5, TimeUnit.SECONDS)

            val failed = result as? DesktopProxyConnection.StartOutcome.Failed
            assertTrue(failed != null)
            assertEquals(
                "Не удалось выполнить операцию VPN. " +
                    "Подробности и причина ошибки доступны в журнале.",
                failed?.message,
            )
            assertFalse(failed?.cleanupComplete ?: true)
            assertEquals(targetFailure, failed?.failure)
            assertEquals(DesktopVpnController.State.FAILED, runtime.snapshot().state)
            assertEquals(listOf("target:opera", "target:masque"), events)
            assertEquals(
                DesktopProxyConnection.StartOutcome.Rejected,
                runtime.startTargets(listOf(first), bypassLan = false).get(5, TimeUnit.SECONDS),
            )
            assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
            assertEquals(DesktopVpnController.State.STOPPED, runtime.snapshot().state)
            assertEquals(1, first.closeCount.get())
            assertEquals(2, retained.closeCount.get())
        } finally {
            runtime.close()
            deleteDesktopPolicyRuntimeTree(directory)
        }
    }

    @Test
    fun `disconnect retries cleanup and repeated stopped disconnect is idempotent`() {
        val directory = Files.createTempDirectory("ozero-policy-runtime-owner-test-")
        val events = mutableListOf<String>()
        val cleanupAttempts = AtomicInteger()
        val runtime = DesktopPolicyRuntime(
            policyStore = desktopPolicyTestStore(directory.resolve("routing.json")),
            runnerFactory = {
                desktopPolicyRuntimeFakeRunner(
                    directory, events,
                    AutoCloseable {
                        if (cleanupAttempts.incrementAndGet() == 1) error("Runtime cleanup failed")
                    }
                )
            },
        )
        val target = DesktopPolicyRuntimeTestTarget("masque", 24001, events)
        try {
            assertEquals(
                DesktopProxyConnection.StartOutcome.Started,
                runtime.startTargets(listOf(target), bypassLan = false).get(5, TimeUnit.SECONDS),
            )
            assertFalse(runtime.disconnect().get(5, TimeUnit.SECONDS))
            assertEquals(DesktopVpnController.State.FAILED, runtime.snapshot().state)
            assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
            assertEquals(2, cleanupAttempts.get())
            assertEquals(1, target.closeCount.get())
            assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
            assertEquals(2, cleanupAttempts.get())
            assertEquals(1, target.closeCount.get())
        } finally {
            runtime.close()
            deleteDesktopPolicyRuntimeTree(directory)
        }
    }
}
