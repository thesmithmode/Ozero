package ru.ozero.desktop.engines.singbox

import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.desktopPolicyTestStore
import ru.ozero.desktop.engines.gfvpn.GfVpnLatencyProbe
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Engine
import ru.ozero.desktop.engines.gfvpn.GfVpnV2PortRaceTest
import ru.ozero.desktop.engines.gfvpn.StagedGfVpnV2Engine
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.singboxfmt.V2RayFmt

internal class ImportedXhttpPolicyTunCleanupTest : SingboxPolicyTunRunnerTestFixture() {
    @ParameterizedTest
    @ValueSource(strings = ["stop", "failure", "cancel", "target-loss"])
    fun `runtime releases imported xhttp and simulated routes and dns`(scenario: String, @TempDir temp: Path) {
        val fixture = Fixture(temp, scenario)
        try {
            fixture.startAndFinish()
            fixture.assertReleased()
        } finally {
            fixture.close()
        }
    }

    private inner class Fixture(private val temp: Path, private val scenario: String) : AutoCloseable {
        private val events: MutableList<String> = CopyOnWriteArrayList()
        private val workspace = Files.createDirectory(temp.resolve("staged"))
        private val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        private val routeEntered = CountDownLatch(1)
        private val quiesced = CountDownLatch(1)
        private lateinit var proxyProcess: GfVpnV2PortRaceTest.SocksReadyProcess
        private var routesApplied = false
        private var dnsApplied = false
        private val target = createTarget()
        private val runner = try {
            createRunner()
        } catch (failure: Throwable) {
            target.close()
            throw failure
        }
        private val runtime = try {
            DesktopPolicyRuntime(
                policyStore = desktopPolicyTestStore(temp.resolve("routing.json")),
                cancelPendingStarts = {},
                runnerFactory = { runner },
            )
        } catch (failure: Throwable) {
            try {
                runner.close()
            } finally {
                target.close()
            }
            throw failure
        }

        private fun createTarget(): PolicyTunTargetProxy {
            val binary = Files.createFile(temp.resolve("xray"))
            assertTrue(binary.toFile().setExecutable(true, true))
            val engine = GfVpnV2Engine(
                binaries = { binary },
                workingRoot = workspace.resolve("sessions"),
                ipv4Hosts = mapOf("node.example" to listOf(HOST)),
                latencyProbe = GfVpnLatencyProbe { 1 },
                record = {},
                processStarter = {
                    GfVpnV2PortRaceTest.SocksReadyProcess(port).also {
                        proxyProcess = it
                        it.onExit().thenRun { events += "proxy.stop" }
                    }
                },
                trafficProbe = { _, _ -> true },
            ).also { it.reserveLoopbackPort = { port } }
            val link = "vless://b831381d-6324-4d53-ad4f-8cda48b30811@node.example:443" +
                "?type=xhttp&security=tls&sni=front.example"
            val imported = ImportedXhttpDesktopEngine(
                V2RayFmt.parseVLESS(link), listOf(HOST), StagedGfVpnV2Engine(engine, workspace),
            )
            return PolicyTunTargetProxy.startOwned(imported, "", listOf(HOST))
        }

        private fun createRunner() = SingboxPolicyTunRunner(
            process = object : PolicyTunProcess by FakeProcess(events) {
                override val supportsRetainedRestart = true
                override val supportsRetainedQuiesce = true
                override fun quiesceRetained(): Boolean {
                    events += "process.quiesce"
                    quiesced.countDown()
                    return true
                }
            },
            deviceFactory = PolicyTunDeviceLeaseFactory {
                events += "device.start"
                AutoCloseable { events += "device.stop" }
            },
            routeFactory = PolicyTunRouteLeaseFactory { config, consent ->
                assertEngineDns(config)
                val hosts = PolicyTunRoutes.resolveStartupGuardedUpstreams(
                    config.upstreamHosts,
                    config.upstreamIpv6Enabled,
                )
                assertEquals(listOf("$HOST/32"), hosts)
                for (linux in listOf(true, false)) {
                    val plan = PolicyTunRoutes.plan(config, hosts, linux, consent, null)
                    assertTrue(plan.tunnelRoutes.containsAll(listOf("0.0.0.0/1", "128.0.0.0/1")))
                    assertEquals(listOf(config.dnsServerAddress), plan.dnsServers)
                    assertEquals(listOf("$HOST/32"), plan.bypassRoutes)
                }
                routesApplied = true
                dnsApplied = true
                events += "routes.start"
                val lease = AutoCloseable {
                    routesApplied = false
                    dnsApplied = false
                    events += "routes.stop"
                }
                if (scenario == "failure") {
                    throw RouteConfigurationException("fake failure", pendingCleanup = lease)
                }
                if (scenario == "cancel") awaitCancellation()
                lease
            },
            privateDataDirectory = temp,
            interfaceProbe = PolicyTunInterfaceProbe { true },
        )

        private fun assertEngineDns(config: SingboxPolicyTunConfig) {
            val root = JSONObject(config.sourceJson)
            val tag = SingboxPolicyTunConfig.ENGINE_DNS_TAG
            assertEquals(tag, root.getJSONObject("route").getString("default_domain_resolver"))
            val servers = root.getJSONObject("dns").getJSONArray("servers")
            val resolver = (0 until servers.length()).map(servers::getJSONObject).single { it.getString("tag") == tag }
            assertEquals("engine", resolver.getString("detour"))
            assertFalse(config.requiresWindowsDirect)
        }

        private fun awaitCancellation() {
            routeEntered.countDown()
            try {
                check(CountDownLatch(1).await(5, TimeUnit.SECONDS))
            } catch (_: InterruptedException) {
                // Return the acquired lease for the runtime to release.
            }
        }

        fun startAndFinish() {
            val attempt = runtime.startTargets(listOf(target), bypassLan = false)
            if (scenario == "cancel") {
                assertTrue(routeEntered.await(5, TimeUnit.SECONDS))
                assertProtected()
                assertTrue(runtime.cancelConnect())
            }
            val outcome = attempt.get(5, TimeUnit.SECONDS)
            when (scenario) {
                "cancel" -> assertEquals(DesktopProxyConnection.StartOutcome.Cancelled, outcome)
                "failure" -> {
                    assertTrue(outcome is DesktopProxyConnection.StartOutcome.Failed)
                    assertFalse((outcome as DesktopProxyConnection.StartOutcome.Failed).cleanupComplete)
                    assertProtected()
                    assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
                }
                else -> {
                    assertEquals(DesktopProxyConnection.StartOutcome.Started, outcome)
                    assertProtected()
                    if (scenario == "target-loss") loseTarget()
                    assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
                }
            }
        }

        private fun loseTarget() {
            proxyProcess.destroy()
            assertTrue(quiesced.await(5, TimeUnit.SECONDS))
            assertTrue(runner.primaryTargetExited())
            assertFalse(runner.canRecoverClassifier)
            assertTrue(runner.recoverClassifier() is SingboxPolicyTunRunner.State.Failed)
            assertTrue(routesApplied && dnsApplied)
            assertFalse("routes.stop" in events)
            assertFalse("device.stop" in events)
            assertEquals(1, events.count { it == "process.start" })
        }

        private fun assertProtected() {
            assertTrue(routesApplied)
            assertTrue(dnsApplied)
            assertTrue(proxyProcess.isAlive)
        }

        fun assertReleased() {
            assertFalse(routesApplied)
            assertFalse(dnsApplied)
            assertFalse(proxyProcess.isAlive)
            assertFalse(Files.exists(workspace))
            assertEquals(1, events.count { it == "routes.start" })
            assertEquals(1, events.count { it == "routes.stop" })
            assertTrue(events.containsAll(listOf("process.stop", "routes.stop", "device.stop", "proxy.stop")))
            assertTrue(events.indexOf("process.stop") < events.indexOf("routes.stop"))
            assertTrue(events.indexOf("routes.stop") < events.indexOf("device.stop"))
            if (scenario == "target-loss") {
                assertTrue(events.indexOf("process.quiesce") < events.indexOf("process.stop"))
            } else {
                assertTrue(events.indexOf("device.stop") < events.indexOf("proxy.stop"))
            }
            ServerSocket(port, 1, InetAddress.getByName("127.0.0.1")).use { assertEquals(port, it.localPort) }
        }

        override fun close() {
            try {
                runtime.close()
            } finally {
                try {
                    runner.close()
                } finally {
                    target.close()
                }
            }
        }
    }

    private companion object {
        const val HOST = "192.0.2.10"
    }
}
