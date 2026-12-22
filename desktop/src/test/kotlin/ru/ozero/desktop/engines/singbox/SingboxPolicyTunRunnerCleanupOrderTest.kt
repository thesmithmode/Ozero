package ru.ozero.desktop.engines.singbox

import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy

internal class SingboxPolicyTunRunnerCleanupOrderTest : SingboxPolicyTunRunnerTestFixture() {
    @Test
    fun `runner owns startup and cleanup in fail-closed order`() {
        val events = mutableListOf<String>()
        val process = FakeProcess(events)
        val runner = runner(process, events)
        val target = target(events)

        assertEquals(SingboxPolicyTunRunner.State.Active, runner.start(validConfig(24000), target))
        assertEquals(listOf("device.start", "process.start", "routes.start"), events)

        assertEquals(SingboxPolicyTunRunner.State.Stopped, runner.stop())
        assertEquals(
            listOf(
                "device.start",
                "process.start",
                "routes.start",
                "process.stop",
                "routes.stop",
                "device.stop",
                "target.stop",
                "engine.close",
            ),
            events,
        )
    }

    @Test
    fun `runner installs Bridge policy routes before starting sing-box`() {
        val events = mutableListOf<String>()
        val process = FakeProcess(events)
        val runner = runner(process, events)
        val outbound = DesktopPolicyTunBridgeTarget(
            engineId = "FPTN",
            interfaceName = "ozero-fptn",
            upstreamHosts = listOf("203.0.113.4"),
        )
        val target = PolicyTunTargetBridge(
            outboundTarget = outbound,
            targetOwner = AutoCloseable { events += "target.stop" },
            exited = { false },
            exit = null,
        )
        val config = SingboxPolicyTunConfig.build(
            DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList()),
            outbound,
        )
        assertEquals(
            listOf(SingboxPolicyTunConfig.BRIDGE_TABLE_INDEX_BASE),
            SingboxPolicyTunConfig.parse(config, outbound).bridgeRouteTables,
        )

        assertEquals(SingboxPolicyTunRunner.State.Active, runner.start(config, listOf(target)))
        assertEquals(listOf("device.start", "routes.start", "process.start"), events)

        assertEquals(SingboxPolicyTunRunner.State.Stopped, runner.stop())
        assertEquals(
            listOf(
                "device.start",
                "routes.start",
                "process.start",
                "process.stop",
                "routes.stop",
                "device.stop",
                "target.stop",
            ),
            events,
        )
    }

    @Test
    fun `both startup paths pass interface readiness probe and startup timeout to sing-box`() {
        for (deferred in listOf(false, true)) {
            val events = mutableListOf<String>()
            val probes = mutableListOf<String>()
            val process = object : PolicyTunProcess {
                private var current: PolicyTunProcess.State = PolicyTunProcess.State.Stopped
                var receivedTimeout: Long? = null
                override fun start(configJson: String, privateDataDirectory: java.nio.file.Path) =
                    error("runner must provide an explicit readiness probe")
                override fun start(
                    configJson: String,
                    privateDataDirectory: java.nio.file.Path,
                    readinessProbe: () -> Boolean,
                    readinessTimeoutMillis: Long,
                ): PolicyTunProcess.State {
                    receivedTimeout = readinessTimeoutMillis
                    events += "process.readiness"
                    assertTrue(readinessProbe())
                    current = PolicyTunProcess.State.Running(1)
                    return current
                }
                override fun state() = current
                override fun exitSignal(): java.util.concurrent.CompletionStage<Int>? = null
                override fun stop() = PolicyTunProcess.State.Stopped
            }
            val outbound = DesktopPolicyTunBridgeTarget("FPTN", "ozero-fptn", listOf("203.0.113.4"))
            val target = PolicyTunTargetBridge(
                outbound, AutoCloseable {}, { false }, null,
                startAfterRoutes = if (deferred) ({ _ -> events += "target.start" }) else null,
            )
            val config = SingboxPolicyTunConfig.build(
                DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList()), outbound,
            )
            val runner = SingboxPolicyTunRunner(
                process,
                PolicyTunDeviceLeaseFactory { AutoCloseable {} },
                PolicyTunRouteLeaseFactory { _, _ ->
                    ResolvedPolicyTunRouteLease(AutoCloseable {}, listOf("203.0.113.4/32"))
                },
                java.nio.file.Path.of("/private"),
                interfaceProbe = object : PolicyTunInterfaceProbe {
                    override fun isReady(interfaceName: String): Boolean {
                        events += "probe:$interfaceName"
                        probes += interfaceName
                        return true
                    }
                    override fun isConfigured(interfaceName: String) = true
                },
                startupTimeoutMillis = 3210,
            )

            assertEquals(SingboxPolicyTunRunner.State.Active, runner.start(config, listOf(target)))
            assertEquals(listOf("ozero-sbox", "ozero-sbox"), probes)
            assertEquals(3210L, process.receivedTimeout)
            if (deferred) {
                assertTrue(events.indexOf("target.start") < events.indexOf("process.readiness"))
            } else {
                assertFalse(events.contains("target.start"))
            }
            assertTrue(events.indexOf("process.readiness") < events.indexOf("probe:ozero-sbox"))
            runner.stop()
        }
    }

    @Test
    fun `failed helper start releases installed bridge routes and permits reconnect`() {
        val events = mutableListOf<String>()
        var attempts = 0
        val originalFailure = IllegalStateException("start failed")
        val process = LinuxHelperPolicyTunProcess(
            stopLease = { _, _ -> events += "helper.stop" },
            startLease = { leaseId, _ ->
                attempts++
                events += "helper.start"
                if (attempts == 1) throw originalFailure
                ru.ozero.desktop.vpn.linux.LinuxHelperSessionLease(
                    leaseId,
                    ru.ozero.desktop.vpn.linux.LinuxHelperReady("READY", pid = 1),
                    CompletableFuture(),
                ) { events += "helper.stop" }
            },
        )
        val runner = runner(process, events)
        val outbound = DesktopPolicyTunBridgeTarget("FPTN", "ozero-fptn", listOf("203.0.113.4"))
        fun bridge() = PolicyTunTargetBridge(outbound, AutoCloseable { events += "target.stop" }, { false }, null)
        val config = SingboxPolicyTunConfig.build(
            DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList()),
            outbound,
        )

        val failed = runner.start(config, listOf(bridge())) as SingboxPolicyTunRunner.State.Failed
        assertEquals(originalFailure, failed.failure?.cause)
        assertEquals(
            listOf(
                "device.start", "routes.start", "helper.start", "helper.stop",
                "routes.stop", "device.stop", "target.stop",
            ),
            events,
        )
        assertEquals(SingboxPolicyTunRunner.State.Active, runner.start(config, listOf(bridge())))
        assertEquals(SingboxPolicyTunRunner.State.Stopped, runner.stop())
    }

    @Test
    fun `process startup failures preserve their detail and clean up before returning`() {
        val cases = listOf(
            PolicyTunProcess.State.Failed("process creation failed") to "process creation failed",
            PolicyTunProcess.State.Stopped to "sing-box did not start.",
        )

        cases.forEach { (startState, expectedMessage) ->
            val events = mutableListOf<String>()
            val process = FakeProcess(events, startState)
            val runner = runner(process, events)

            val failed = runner.start(validConfig(24000), target(events)) as SingboxPolicyTunRunner.State.Failed
            assertEquals(expectedMessage, failed.message)
            assertTrue(failed.failure != null)
            assertEquals(
                listOf("device.start", "process.start", "process.stop", "device.stop", "target.stop", "engine.close"),
                events,
            )
        }
    }

    @Test
    fun `unexpected process exit keeps route and device leases until explicit stop`() {
        val events = mutableListOf<String>()
        val process = FakeProcess(events)
        val runner = runner(process, events)
        val target = target(events)
        runner.start(validConfig(24000), target)

        process.exit.complete(9)
        assertTrue(runner.state() is SingboxPolicyTunRunner.State.Failed)
        assertFalse(events.contains("routes.stop"))
        assertFalse(events.contains("device.stop"))
        assertFalse(events.contains("target.stop"))

        runner.stop()
        assertTrue(events.indexOf("routes.stop") > events.indexOf("process.stop"))
        assertTrue(events.indexOf("device.stop") > events.indexOf("routes.stop"))
        assertTrue(events.indexOf("target.stop") > events.indexOf("device.stop"))
    }

    @Test
    fun `failed readiness stops process and releases device before target`() {
        val events = mutableListOf<String>()
        val process = FakeProcess(events)
        val runner = SingboxPolicyTunRunner(
            process = process,
            deviceFactory = PolicyTunDeviceLeaseFactory {
                events += "device.start"
                AutoCloseable {
                    events +=
                        "device.stop"
                }
            },
            routeFactory = PolicyTunRouteLeaseFactory { _, _ -> error("route lease must not start") },
            privateDataDirectory = Path.of("/private"),
            interfaceProbe = PolicyTunInterfaceProbe { false },
            startupTimeoutMillis = 1,
            pollIntervalMillis = 1,
        )
        val target = target(events)
        val state = runner.start(validConfig(24000), target)

        assertTrue(state is SingboxPolicyTunRunner.State.Failed)
        assertEquals(
            listOf("device.start", "process.start", "process.stop", "device.stop", "target.stop", "engine.close"),
            events,
        )
    }

    @Test
    fun `bridge start accepts a helper-owned TUN that is up before sing-box attaches its carrier`() {
        val events = mutableListOf<String>()
        val probed = mutableListOf<String>()
        val runner = SingboxPolicyTunRunner(
            process = FakeProcess(events),
            deviceFactory = PolicyTunDeviceLeaseFactory {
                events += "device.start"
                AutoCloseable { events += "device.stop" }
            },
            routeFactory = PolicyTunRouteLeaseFactory { _, _ ->
                events += "routes.start"
                AutoCloseable { events += "routes.stop" }
            },
            privateDataDirectory = Path.of("/private"),
            interfaceProbe = object : PolicyTunInterfaceProbe {
                override fun isReady(interfaceName: String): Boolean {
                    probed += "ready"
                    return events.contains("process.start")
                }

                override fun isConfigured(interfaceName: String): Boolean {
                    probed += "configured"
                    return true
                }
            },
            startupTimeoutMillis = 1_000,
            pollIntervalMillis = 1,
        )
        val bridge = PolicyTunTargetBridge(
            DesktopPolicyTunBridgeTarget(
                engineId = "WARP",
                interfaceName = "ozero-warp0",
                upstreamHosts = listOf("162.159.192.1"),
                parentHelperLeaseId = "12345678-1234-4234-8234-123456789abc",
            ),
            targetOwner = AutoCloseable { events += "target.stop" },
            exited = { false },
            exit = null,
        )

        val state = runner.start(DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList()), listOf(bridge))

        assertTrue(state is SingboxPolicyTunRunner.State.Active, state.toString())
        assertEquals("configured", probed.first())
        assertEquals(listOf("device.start", "routes.start", "process.start"), events)
        runner.stop()
    }

    @Test
    fun `linux sysfs state reports administrative up without requiring carrier`() {
        val root = java.nio.file.Files.createTempDirectory("ozero-sysfs-")
        try {
            fun flags(name: String, value: String) {
                java.nio.file.Files.createDirectories(root.resolve(name))
                java.nio.file.Files.writeString(root.resolve(name).resolve("flags"), value)
            }
            flags("ozero-sbox", "0x1091\n")
            flags("ozero-down", "0x1090\n")
            flags("ozero-bad", "not-hex\n")
            val state = LinuxSysfsInterfaceState(root)

            assertTrue(state.isAdministrativelyUp("ozero-sbox"))
            assertFalse(state.isAdministrativelyUp("ozero-down"))
            assertFalse(state.isAdministrativelyUp("ozero-bad"))
            assertFalse(state.isAdministrativelyUp("ozero-missing"))
            assertFalse(state.isAdministrativelyUp("../ozero-sbox"))
            assertFalse(state.isAdministrativelyUp("x".repeat(16)))
        } finally {
            java.nio.file.Files.walk(root).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach(java.nio.file.Files::delete)
            }
        }
    }

    @Test
    fun `route cleanup failure retains device and target for retry`() {
        val events = mutableListOf<String>()
        val process = FakeProcess(events)
        var failClose = true
        val runner = SingboxPolicyTunRunner(
            process = process,
            deviceFactory = PolicyTunDeviceLeaseFactory {
                events += "device.start"
                AutoCloseable {
                    events +=
                        "device.stop"
                }
            },
            routeFactory = PolicyTunRouteLeaseFactory { _, _ ->
                events += "routes.start"
                AutoCloseable {
                    events += "routes.stop"
                    if (failClose) error("cleanup failed")
                }
            },
            privateDataDirectory = Path.of("/private"),
            interfaceProbe = PolicyTunInterfaceProbe { true },
        )
        val target = target(events)
        runner.start(validConfig(24000), target)

        assertTrue(runner.stop() is SingboxPolicyTunRunner.State.Failed)
        assertFalse(events.contains("device.stop"))
        assertFalse(events.contains("target.stop"))
        failClose = false
        assertEquals(SingboxPolicyTunRunner.State.Stopped, runner.stop())
        assertTrue(events.indexOf("routes.stop") < events.indexOf("device.stop"))
    }

    @Test
    fun `target cleanup retry does not close targets already released`() {
        val events = mutableListOf<String>()
        var failFirstTargetClose = true
        val first = targetWithCloseAction(events, "OPERA", 24000) {
            if (failFirstTargetClose) {
                failFirstTargetClose = false
                error("first target close failed")
            }
        }
        val second = targetWithCloseAction(events, "MASQUE", 24001) {}
        val process = FakeProcess(events)
        val runner = runner(process, events)
        val policy = DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList())

        assertEquals(SingboxPolicyTunRunner.State.Active, runner.start(policy, listOf(first, second)))
        assertTrue(runner.stop() is SingboxPolicyTunRunner.State.Failed)
        assertEquals(1, events.count { it == "MASQUE.session.close" })
        assertEquals(1, events.count { it == "MASQUE.engine.close" })
        assertEquals(1, events.count { it == "OPERA.session.close" })
        assertEquals(1, events.count { it == "OPERA.engine.close" })

        assertEquals(SingboxPolicyTunRunner.State.Stopped, runner.stop())

        assertEquals(1, events.count { it == "MASQUE.session.close" })
        assertEquals(1, events.count { it == "MASQUE.engine.close" })
        assertEquals(2, events.count { it == "OPERA.session.close" })
        assertEquals(2, events.count { it == "OPERA.engine.close" })
        assertTrue(events.indexOf("MASQUE.engine.close") < events.indexOf("OPERA.session.close"))
        assertTrue(events.lastIndexOf("OPERA.engine.close") > events.lastIndexOf("OPERA.session.close"))
    }
}
