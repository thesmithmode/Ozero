package ru.ozero.desktop.engines.singbox

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.desktopPolicyTestStore
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.desktop.vpn.forwarder.SocksEndpoint

class DesktopPolicyRuntimeEngineLifecycleTest {
    @Test
    fun `connect with engine publishes its endpoint verifies and releases owned resources on disconnect`() {
        val directory = Files.createTempDirectory("ozero-policy-runtime-engine-test-")
        val events = mutableListOf<String>()
        val runtime = DesktopPolicyRuntime(
            policyStore = desktopPolicyTestStore(directory.resolve("routing.json")),
            runnerFactory = { desktopPolicyRuntimeFakeRunner(directory, events) },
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
            deleteDesktopPolicyRuntimeTree(directory)
        }
    }

    @Test
    fun `engine startup failure reports its cause and closes the engine owner`() {
        val directory = Files.createTempDirectory("ozero-policy-runtime-engine-failure-test-")
        val events = mutableListOf<String>()
        val runtime = DesktopPolicyRuntime(
            policyStore = desktopPolicyTestStore(directory.resolve("routing.json")),
            runnerFactory = { desktopPolicyRuntimeFakeRunner(directory, events) },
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
            deleteDesktopPolicyRuntimeTree(directory)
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
            policyStore = desktopPolicyTestStore(directory.resolve("routing.json")),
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
            deleteDesktopPolicyRuntimeTree(directory)
        }
    }

    @Test
    fun `invalid stored routing closes unstarted owner before allocating a session`() {
        val directory = Files.createTempDirectory("ozero-policy-runtime-policy-read-failure-")
        val events = mutableListOf<String>()
        val policyFile = directory.resolve("routing.json")
        Files.writeString(policyFile, "not-json")
        val runtime = DesktopPolicyRuntime(
            policyStore = DesktopRoutingPolicyStore(policyFile),
            runnerFactory = { desktopPolicyRuntimeFakeRunner(directory, events) },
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
            assertEquals(0, engine.sessionCloseCount)
            assertEquals(null, engine.configJson)
            assertEquals(1, engine.engineCloseCount)
            assertFalse(runtime.snapshot().operationPending)
            assertEquals(emptyList<String>(), runtime.snapshot().liveEngineIds)
            assertEquals(listOf("engine:close:MASQUE"), events)
            assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
        } finally {
            runtime.close()
            deleteDesktopPolicyRuntimeTree(directory)
        }
    }

    @Test
    fun `additional engine factories release acquired targets and block restart until cleanup succeeds`() {
        val directory = Files.createTempDirectory("ozero-policy-runtime-factories-")
        val events = mutableListOf<String>()
        val runtime = DesktopPolicyRuntime(
            policyStore = desktopPolicyTestStore(directory.resolve("routing.json")),
            runnerFactory = { desktopPolicyRuntimeFakeRunner(directory, events) },
        )
        val engine = RecordingProxyEngine("MASQUE", events)
        val extra = DesktopPolicyRuntimeTestTarget("opera", 25002, events, failFirstClose = true)
        val factory = PolicyTunTargetFactory("opera") { extra }

        fun connect(vararg factories: PolicyTunTargetFactory) = runtime.connectWithOutcome(
            engine, "{}", listOf("api.example"), false, additionalTargetFactories = factories.toList(),
        ).get(5, TimeUnit.SECONDS)

        try {
            val duplicate = connect(factory, factory) as DesktopProxyConnection.StartOutcome.Failed
            assertTrue(duplicate.failure is IllegalArgumentException)
            assertFalse(duplicate.cleanupComplete)
            assertEquals(1, extra.closeCount.get())
            assertEquals(1, engine.sessionCloseCount)
            assertEquals(1, engine.engineCloseCount)
            assertEquals(DesktopProxyConnection.StartOutcome.Rejected, connect())
            assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
            assertEquals(2, extra.closeCount.get())

            val mismatch = connect(
                PolicyTunTargetFactory("warp") {
                    extra
                }
            ) as DesktopProxyConnection.StartOutcome.Failed
            assertTrue(mismatch.failure is IllegalArgumentException)
            assertTrue(mismatch.cleanupComplete)
            assertEquals(3, extra.closeCount.get())
            assertEquals(2, engine.sessionCloseCount)
            assertEquals(2, engine.engineCloseCount)
            assertFalse(events.contains("process:start"))
            assertTrue(runtime.stopAndClose())
            assertEquals(DesktopProxyConnection.StartOutcome.Rejected, connect())
        } finally {
            runtime.close()
            deleteDesktopPolicyRuntimeTree(directory)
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
}
