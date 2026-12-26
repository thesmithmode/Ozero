package ru.ozero.desktop.engines.singbox

import java.nio.file.Path
import java.util.concurrent.CompletionStage
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RoutePlan

internal class WindowsPolicyDirectLifecycleTest : SingboxPolicyTunRunnerTestFixture() {
    @Test
    fun `failed direct preparation cleans up before any process or route start`() {
        val events = mutableListOf<String>()
        val process = FakeProcess(events)
        val bridge = object : WindowsPolicyTunBridge {
            override val hasPendingDirect = true
            override fun prepareDirect(config: SingboxPolicyTunConfig, process: PolicyTunProcess) {
                events += "direct.prepare"
                throw IllegalStateException("preparation failed")
            }
            override fun closeDirectTransport() {
                events += "direct.stop"
            }
            override fun releaseDirect() {
                events += "direct.release"
            }
            override fun singboxConfig(config: SingboxPolicyTunConfig) = error("must not build config")
            override fun isReady(processPid: Long) = false
            override fun activate(
                config: SingboxPolicyTunConfig,
                routePlan: RoutePlan,
                processExit: CompletionStage<Int>?,
            ): ResolvedPolicyTunRouteLease = error("must not activate routes")
        }
        val runner = SingboxPolicyTunRunner(
            process = process,
            deviceFactory = PolicyTunDeviceLeaseFactory { error("must not create device") },
            routeFactory = PolicyTunRouteLeaseFactory { _, _ -> error("must not activate routes") },
            privateDataDirectory = Path.of("/private"),
            windowsPolicyHev = bridge,
        )
        val proxy = target(events)
        assertTrue(runner.start(validConfig(proxy.port), proxy) is SingboxPolicyTunRunner.State.Failed)
        assertEquals(
            listOf("direct.prepare", "direct.stop", "process.stop", "direct.release", "target.stop", "engine.close"),
            events,
        )
    }

    @Test
    fun `direct cleanup failure retains process and routes until retry`() {
        val events = mutableListOf<String>()
        val process = FakeProcess(events)
        var failTransport = true
        var owned = false
        val bridge = object : WindowsPolicyTunBridge {
            override val hasPendingDirect: Boolean get() = owned
            override fun prepareDirect(config: SingboxPolicyTunConfig, process: PolicyTunProcess) {
                events += "direct.prepare"
                owned = true
            }
            override fun registerClassifier(processPid: Long) {
                assertEquals(12L, processPid)
                events += "direct.register"
            }
            override fun closeDirectTransport() {
                events += "direct.stop"
                if (failTransport) throw IllegalStateException("pending")
            }
            override fun releaseDirect() {
                events += "direct.release"
                owned = false
            }
            override fun singboxConfig(config: SingboxPolicyTunConfig) = config.sourceJson
            override fun isReady(processPid: Long) = true
            override fun activate(
                config: SingboxPolicyTunConfig,
                routePlan: RoutePlan,
                processExit: CompletionStage<Int>?,
            ): ResolvedPolicyTunRouteLease = error("The fixture owns route activation")
        }
        val runner = SingboxPolicyTunRunner(
            process = process,
            deviceFactory = PolicyTunDeviceLeaseFactory { AutoCloseable { events += "device.stop" } },
            routeFactory = PolicyTunRouteLeaseFactory { _, _ -> AutoCloseable { events += "route.stop" } },
            privateDataDirectory = Path.of("/private"),
            windowsPolicyHev = bridge,
            allowWindowsDirectSmoke = true,
        )
        val proxy = target(events)
        assertEquals(SingboxPolicyTunRunner.State.Active, runner.start(validConfig(proxy.port), proxy))
        events.clear()
        assertTrue(runner.stop() is SingboxPolicyTunRunner.State.Failed)
        assertEquals(listOf("direct.stop"), events)
        assertTrue(runner.hasPendingCleanup())
        failTransport = false
        assertEquals(SingboxPolicyTunRunner.State.Stopped, runner.stop())
        assertEquals(
            listOf(
                "direct.stop", "direct.stop", "process.stop", "route.stop", "direct.release", "device.stop",
                "target.stop", "engine.close",
            ),
            events,
        )
    }
}
