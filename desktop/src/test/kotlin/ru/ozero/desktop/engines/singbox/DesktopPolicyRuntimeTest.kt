package ru.ozero.desktop.engines.singbox

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.desktop.vpn.forwarder.SocksEndpoint

class DesktopPolicyRuntimeTest {
    @Test
    fun `connect with engine publishes its endpoint verifies and releases owned resources on disconnect`() {
        val directory = Files.createTempDirectory("ozero-policy-runtime-engine-test-")
        val events = mutableListOf<String>()
        val runtime = DesktopPolicyRuntime(
            policyStore = DesktopRoutingPolicyStore(directory.resolve("routing.json")),
            runnerFactory = { fakeRunner(directory, events) },
        )
        val engine = RecordingProxyEngine("MASQUE", events)

        try {
            assertFalse(runtime.markVerified())
            assertEquals(
                DesktopProxyConnection.StartOutcome.Started,
                runtime.connectWithOutcome(
                    engine = engine,
                    configJson = "{\"profile\":\"selected\"}",
                    upstreamHosts = listOf("api.example"),
                    bypassLan = false,
                ).get(5, TimeUnit.SECONDS),
            )

            assertEquals("{\"profile\":\"selected\"}", engine.configJson)
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)
            assertEquals(listOf("MASQUE"), runtime.snapshot().liveEngineIds)
            assertEquals(SocksEndpoint("127.0.0.1", 25001), runtime.snapshot().activeProxyEndpoint)
            assertTrue(runtime.markVerified())
            assertEquals(DesktopVpnController.State.VERIFIED, runtime.snapshot().state)
            val rejected = runtime.connectWithOutcome(
                engine = RecordingProxyEngine("opera", events),
                configJson = "{}",
                upstreamHosts = listOf("api.example"),
                bypassLan = false,
            ).get(1, TimeUnit.SECONDS)
            assertEquals(DesktopProxyConnection.StartOutcome.Rejected, rejected)

            assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
            assertEquals(DesktopVpnController.State.STOPPED, runtime.snapshot().state)
            assertNull(runtime.snapshot().activeProxyEndpoint)
            assertEquals(1, engine.sessionCloseCount)
            assertEquals(1, engine.engineCloseCount)
        } finally {
            runtime.close()
            deleteTree(directory)
        }
    }

    @Test
    fun `engine startup failure reports its cause and closes the engine owner`() {
        val directory = Files.createTempDirectory("ozero-policy-runtime-engine-failure-test-")
        val events = mutableListOf<String>()
        val runtime = DesktopPolicyRuntime(
            policyStore = DesktopRoutingPolicyStore(directory.resolve("routing.json")),
            runnerFactory = { fakeRunner(directory, events) },
        )
        val failure = IllegalStateException("engine startup token=private-value")
        val engine = RecordingProxyEngine("MASQUE", events, startFailure = failure)

        try {
            val result = runtime.connectWithOutcome(
                engine = engine,
                configJson = "{}",
                upstreamHosts = listOf("api.example"),
                bypassLan = false,
            ).get(5, TimeUnit.SECONDS)

            val failed = result as? DesktopProxyConnection.StartOutcome.Failed
            assertTrue(failed != null)
            assertTrue(failed?.cleanupComplete == true)
            assertEquals(failure.message, failed?.failure?.message)
            assertEquals(failure.message, runtime.snapshot().diagnosticFailure?.message)
            assertFalse(runtime.snapshot().operationPending)
            assertFalse(runtime.snapshot().errorMessage.orEmpty().contains("private-value"))
            assertEquals(1, engine.engineCloseCount)
            assertEquals(0, engine.sessionCloseCount)
            assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
        } finally {
            runtime.close()
            deleteTree(directory)
        }
    }

    @Test
    fun `runner startup failure closes the engine session and reports complete cleanup`() {
        val directory = Files.createTempDirectory("ozero-policy-runtime-runner-failure-test-")
        val events = mutableListOf<String>()
        val processFailure = IllegalStateException("process token=private-value")
        val process = object : PolicyTunProcess {
            @Volatile private var current: PolicyTunProcess.State = PolicyTunProcess.State.Stopped

            override fun start(configJson: String, privateDataDirectory: Path): PolicyTunProcess.State {
                events += "process:start"
                return PolicyTunProcess.State.Failed("process startup failed", processFailure).also { current = it }
            }

            override fun state(): PolicyTunProcess.State = current
            override fun exitSignal(): CompletableFuture<Int>? = null
            override fun stop(): PolicyTunProcess.State {
                events += "process:stop"
                return PolicyTunProcess.State.Stopped.also { current = it }
            }
        }
        val runtime = DesktopPolicyRuntime(
            policyStore = DesktopRoutingPolicyStore(directory.resolve("routing.json")),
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
        val engine = RecordingProxyEngine("MASQUE", events)

        try {
            val result = runtime.connectWithOutcome(
                engine = engine,
                configJson = "{}",
                upstreamHosts = listOf("api.example"),
                bypassLan = false,
            ).get(5, TimeUnit.SECONDS)

            val failed = result as? DesktopProxyConnection.StartOutcome.Failed
            assertTrue(failed != null)
            assertTrue(failed?.cleanupComplete == true)
            assertEquals("process startup failed", failed?.failure?.message)
            assertEquals("process startup failed", runtime.snapshot().diagnosticFailure?.message)
            assertFalse(runtime.snapshot().operationPending)
            assertFalse(runtime.snapshot().errorMessage.orEmpty().contains("private-value"))
            assertEquals(1, engine.sessionCloseCount)
            assertEquals(1, engine.engineCloseCount)
            assertFalse(events.contains("routes:activate"))
            assertFalse(events.contains("routes:close"))
            assertTrue(events.indexOf("process:stop") < events.indexOf("device:close"))
            assertTrue(events.indexOf("device:close") < events.indexOf("engine:session-close:MASQUE"))
            assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
        } finally {
            runtime.close()
            deleteTree(directory)
        }
    }

    @Test
    fun `multiple live target IDs are reported and closed once in reverse ownership order`() {
        val directory = Files.createTempDirectory("ozero-policy-runtime-test-")
        val events = mutableListOf<String>()
        val runtime = DesktopPolicyRuntime(
            policyStore = DesktopRoutingPolicyStore(directory.resolve("routing.json")),
            runnerFactory = { fakeRunner(directory, events) },
        )
        val first = TestTarget("masque", 24001, events)
        val result = runtime.startTargets(
            targets = listOf(first),
            bypassLan = false,
            targetFactories = listOf(PolicyTunTargetFactory("opera") { TestTarget("opera", 24002, events) }),
            activeEngineId = "masque",
        ).get(5, TimeUnit.SECONDS)

        assertEquals(DesktopProxyConnection.StartOutcome.Started, result)
        assertEquals(listOf("masque", "opera"), runtime.snapshot().liveEngineIds)
        assertEquals(SocksEndpoint("127.0.0.1", 24001), runtime.snapshot().activeProxyEndpoint)
        assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
        assertNull(runtime.snapshot().activeProxyEndpoint)
        assertEquals(1, first.closeCount.get())
        assertEquals(1, events.count { it == "target:opera" })
        assertTrue(events.indexOf("process:stop") < events.indexOf("routes:close"))
        assertTrue(events.indexOf("routes:close") < events.indexOf("device:close"))
        assertTrue(events.indexOf("device:close") < events.indexOf("target:opera"))
        assertTrue(events.indexOf("target:opera") < events.indexOf("target:masque"))
        runtime.close()
        deleteTree(directory)
    }

    @Test
    fun `target factory failure before runner start closes only created targets`() {
        val directory = Files.createTempDirectory("ozero-policy-runtime-factory-test-")
        val events = mutableListOf<String>()
        val runnerCreations = AtomicInteger()
        val runtime = DesktopPolicyRuntime(
            policyStore = DesktopRoutingPolicyStore(directory.resolve("routing.json")),
            runnerFactory = {
                runnerCreations.incrementAndGet()
                fakeRunner(directory, events)
            },
        )
        val existing = TestTarget("masque", 24001, events)
        val failedTarget = TestTarget("wrong-id", 24002, events)
        val outcome = runtime.startTargets(
            targets = listOf(existing),
            bypassLan = false,
            targetFactories = listOf(PolicyTunTargetFactory("opera") { failedTarget }),
            activeEngineId = "masque",
        ).get(5, TimeUnit.SECONDS)

        assertTrue(outcome is DesktopProxyConnection.StartOutcome.Failed)
        assertEquals(0, runnerCreations.get())
        assertEquals(1, existing.closeCount.get())
        assertEquals(1, failedTarget.closeCount.get())
        assertFalse(runtime.snapshot().liveEngineIds.isNotEmpty())
        runtime.close()
        deleteTree(directory)
    }

    @Test
    fun `duplicate and mismatched target factories fail before runner creation and close owned targets`() {
        val directory = Files.createTempDirectory("ozero-policy-runtime-target-identity-test-")
        val events = mutableListOf<String>()
        val runnerCreations = AtomicInteger()
        val runtime = DesktopPolicyRuntime(
            policyStore = DesktopRoutingPolicyStore(directory.resolve("routing.json")),
            runnerFactory = {
                runnerCreations.incrementAndGet()
                fakeRunner(directory, events)
            },
        )
        val initial = TestTarget("masque", 24001, events)
        val unexpected = TestTarget("opera", 24002, events)

        try {
            val duplicate = runtime.startTargets(
                targets = listOf(initial),
                bypassLan = false,
                targetFactories = listOf(
                    PolicyTunTargetFactory("masque") {
                        error("Duplicate target factory must not be invoked")
                    }
                ),
            ).get(5, TimeUnit.SECONDS)
            assertTrue(duplicate is DesktopProxyConnection.StartOutcome.Failed)
            assertEquals(0, runnerCreations.get())
            assertEquals(1, initial.closeCount.get())

            val mismatched = runtime.startTargets(
                targets = listOf(initial),
                bypassLan = false,
                targetFactories = listOf(PolicyTunTargetFactory("tgwss") { unexpected }),
            ).get(5, TimeUnit.SECONDS)
            assertTrue(mismatched is DesktopProxyConnection.StartOutcome.Failed)
            assertEquals(0, runnerCreations.get())
            assertEquals(2, initial.closeCount.get())
            assertEquals(1, unexpected.closeCount.get())
            assertEquals(DesktopVpnController.State.STOPPED, runtime.snapshot().state)
        } finally {
            runtime.close()
            deleteTree(directory)
        }
    }

    @Test
    fun `failed target preparation preserves its diagnostic cause and clears pending state`() {
        val directory = Files.createTempDirectory("ozero-policy-runtime-diagnostics-test-")
        val runtime = DesktopPolicyRuntime(DesktopRoutingPolicyStore(directory.resolve("routing.json")))
        val startFailure = IllegalStateException("startup token=private-value")

        try {
            val result = runtime.startTargets(
                targets = emptyList(),
                bypassLan = false,
                targetFactories = listOf(PolicyTunTargetFactory("smoke") { throw startFailure }),
                activeEngineId = "smoke",
            ).get(5, TimeUnit.SECONDS)

            val failed = result as? DesktopProxyConnection.StartOutcome.Failed
            assertTrue(failed != null)
            assertEquals(startFailure, failed?.failure)
            assertFalse(runtime.snapshot().operationPending)
            assertEquals(startFailure, runtime.snapshot().diagnosticFailure)
            assertNull(runtime.snapshot().activeProxyEndpoint)
        } finally {
            runtime.close()
            deleteTree(directory)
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
            policyStore = DesktopRoutingPolicyStore(directory.resolve("routing.json")),
            runnerFactory = {
                SingboxPolicyTunRunner(
                    process = FakeProcess(events),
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
        val target = TestTarget("masque", 24001, events)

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
            deleteTree(directory)
        }
    }

    @Test
    fun `route stop failure remains diagnostic while user-facing cleanup error is sanitized`() {
        val directory = Files.createTempDirectory("ozero-policy-runtime-stop-diagnostics-")
        val events = mutableListOf<String>()
        val stopCause = IllegalArgumentException("adapter secret=adapter-secret")
        val stopFailure = IllegalStateException("route cleanup path=/private/routes", stopCause)
        val cleanupAttempts = AtomicInteger()
        val runtime = DesktopPolicyRuntime(
            policyStore = DesktopRoutingPolicyStore(directory.resolve("routing.json")),
            runnerFactory = {
                SingboxPolicyTunRunner(
                    process = FakeProcess(events),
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
        val target = TestTarget("masque", 24001, events)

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
            assertSame(stopFailure, runtime.snapshot().diagnosticFailure)
        } finally {
            runtime.close()
            deleteTree(directory)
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
        val target = TestTarget("masque", 24001, events)
        val runtime = DesktopPolicyRuntime(
            policyStore = DesktopRoutingPolicyStore(directory.resolve("routing.json")),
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
            deleteTree(directory)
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
            policyStore = DesktopRoutingPolicyStore(directory.resolve("routing.json")),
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
                    targets = listOf(TestTarget("masque", 24001, events)),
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
            deleteTree(directory)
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
            policyStore = DesktopRoutingPolicyStore(directory.resolve("routing.json")),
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
        val target = TestTarget("masque", 24001, events)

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
            deleteTree(directory)
        }
    }

    @Test
    fun `failed startup retains only targets that still need cleanup`() {
        val directory = Files.createTempDirectory("ozero-policy-runtime-cleanup-test-")
        val events = mutableListOf<String>()
        val runtime = DesktopPolicyRuntime(DesktopRoutingPolicyStore(directory.resolve("routing.json")))
        val first = TestTarget("masque", 24001, events)
        val retained = TestTarget("opera", 24002, events, failFirstClose = true)
        val targetFailure = IllegalStateException("Target startup failed")
        try {
            val result = runtime.startTargets(
                targets = listOf(first, retained),
                bypassLan = false,
                targetFactories = listOf(PolicyTunTargetFactory("masterdns") { throw targetFailure }),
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
            deleteTree(directory)
        }
    }

    @Test
    fun `disconnect retries cleanup and repeated stopped disconnect is idempotent`() {
        val directory = Files.createTempDirectory("ozero-policy-runtime-owner-test-")
        val events = mutableListOf<String>()
        val cleanupAttempts = AtomicInteger()
        val runtime = DesktopPolicyRuntime(
            policyStore = DesktopRoutingPolicyStore(directory.resolve("routing.json")),
            runnerFactory = {
                fakeRunner(
                    directory, events,
                    AutoCloseable {
                        if (cleanupAttempts.incrementAndGet() == 1) error("Runtime cleanup failed")
                    }
                )
            },
        )
        val target = TestTarget("masque", 24001, events)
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
            deleteTree(directory)
        }
    }

    @Test
    fun `policy load failure closes started but untransferred engine target`() {
        val directory = Files.createTempDirectory("ozero-policy-runtime-policy-read-failure-")
        val events = mutableListOf<String>()
        val policyFile = directory.resolve("routing.json")
        Files.writeString(policyFile, "not-json")
        val runtime = DesktopPolicyRuntime(
            policyStore = DesktopRoutingPolicyStore(policyFile),
            runnerFactory = { fakeRunner(directory, events) },
        )
        val engine = RecordingProxyEngine("MASQUE", events)

        try {
            val result = runtime.connectWithOutcome(
                engine = engine,
                configJson = "{}",
                upstreamHosts = listOf("api.example"),
                bypassLan = false,
            ).get(5, TimeUnit.SECONDS)

            val failed = result as? DesktopProxyConnection.StartOutcome.Failed
            assertTrue(failed != null)
            assertTrue(failed?.cleanupComplete == true)
            assertTrue(failed?.failure is java.io.IOException)
            assertEquals(1, engine.sessionCloseCount)
            assertEquals(1, engine.engineCloseCount)
            assertFalse(runtime.snapshot().operationPending)
            assertEquals(emptyList<String>(), runtime.snapshot().liveEngineIds)
            assertTrue(events.indexOf("engine:session-close:MASQUE") < events.indexOf("engine:close:MASQUE"))
            assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
        } finally {
            runtime.close()
            deleteTree(directory)
        }
    }

    private fun fakeRunner(
        directory: Path,
        events: MutableList<String>,
        runtimeOwner: AutoCloseable? = null,
    ) = SingboxPolicyTunRunner(
        process = FakeProcess(events),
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
        runtimeOwner = runtimeOwner,
    )

    private class FakeProcess(private val events: MutableList<String>) : PolicyTunProcess {
        @Volatile private var current: PolicyTunProcess.State = PolicyTunProcess.State.Stopped

        override fun start(configJson: String, privateDataDirectory: Path): PolicyTunProcess.State {
            events += "process:start"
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

    private class RecordingProxyEngine(
        override val id: String,
        private val events: MutableList<String>,
        private val startFailure: Throwable? = null,
    ) : DesktopProxyEngine, AutoCloseable {
        var configJson: String? = null
            private set
        var sessionCloseCount = 0
            private set
        var engineCloseCount = 0
            private set

        override fun start(configJson: String): ProxyEngineSession {
            this.configJson = configJson
            events += "engine:start:$id"
            startFailure?.let { throw it }
            return ProxyEngineSession("127.0.0.1", 25001) {
                sessionCloseCount++
                events += "engine:session-close:$id"
            }
        }

        override fun close() {
            engineCloseCount++
            events += "engine:close:$id"
        }
    }

    private class TestTarget(
        override val engineId: String,
        override val port: Int,
        private val events: MutableList<String>,
        private val failFirstClose: Boolean = false,
    ) : PolicyTunTarget {
        val closeCount = AtomicInteger()
        override val upstreamHosts: List<String> = listOf("${engineId.lowercase()}.example")
        override val isBridge: Boolean = false
        override val interfaceName: String? = null
        override val host: String = "127.0.0.1"
        override val parentHelperLeaseId: String? = null
        override val startsAfterProtectedRoutes: Boolean = false
        override fun startAfterProtectedRoutes(bypassRoutes: Collection<String>) = Unit
        override fun exitSignal(): CompletionStage<*>? = null
        override fun isExited(): Boolean = false
        override fun outboundJson(): JSONObject = JSONObject()
            .put("type", "socks")
            .put("tag", "engine")
            .put("server", host)
            .put("server_port", port)

        override fun close() {
            val attempt = closeCount.incrementAndGet()
            events += "target:$engineId"
            if (failFirstClose && attempt == 1) error("Target cleanup failed")
        }
    }

    private fun deleteTree(path: Path) {
        if (!Files.exists(path)) return
        Files.walk(path).use { entries ->
            entries.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }
}
