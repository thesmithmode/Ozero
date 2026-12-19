package ru.ozero.desktop.engines.singbox

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import ru.ozero.desktop.OwnedSingboxProxyEngine
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.startByeDpiSingboxChainWithOutcome
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.DesktopProxyRuntimeController
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.forwarder.HevPrivilegedProvider
import ru.ozero.desktop.vpn.forwarder.HevSocksTunnelConfig
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBroker
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerClient
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.routing.RoutePlan

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class BundledSingboxAdmissionTest {
    @TempDir
    lateinit var directory: Path

    private fun profile() = SingboxDesktopProfile.parse(
        """
        {
            "inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":1080}],
            "outbounds":[{"type":"socks","server":"192.0.2.1","server_port":1080}]
        }
        """.trimIndent(),
    )

    @Test
    fun `chain rejects unsupported head without reserving the routing runtime`() {
        val store = DesktopRoutingPolicyStore(directory.resolve("policy.json"))
        DesktopPolicyRuntime(store) { error("Unexpected routing") }.use { runtime ->
            withHost("Plan9") {
                val result = startByeDpiSingboxChainWithOutcome(profile(), runtime, false)
                    .get(5, TimeUnit.SECONDS) as DesktopEngineStartOutcome.Failed
                assertTrue(result.cleanupComplete)
                assertEquals("Bundled ByeDPI supports Linux and Windows only", result.message)
            }
            withHost("Windows 11") {
                val result = startByeDpiSingboxChainWithOutcome(profile(), runtime, false)
                    .get(5, TimeUnit.SECONDS) as DesktopEngineStartOutcome.Failed
                assertTrue(result.cleanupComplete)
                assertTrue(result.message.contains("WFP") || result.message == "Bundled ByeDPI resource is missing")
            }
            assertEquals(DesktopVpnController.State.STOPPED, runtime.snapshot().state)
            assertNull(runtime.snapshot().engineId)
            assertFalse(runtime.snapshot().operationPending)
        }
    }

    @Test
    fun `owned proxy startup without a runtime binary fails and releases its private directory`() {
        val folder = Files.createDirectory(directory.resolve("runtime"))
        Files.writeString(folder.resolve("temporary"), "test")
        val runtime = BundledSingboxRuntime(folder.resolve("missing"), folder)
        val engine = OwnedSingboxProxyEngine(runtime, profile())
        engine.use {
            val failure = assertThrows(IllegalStateException::class.java) { engine.start("{}") }
            assertTrue(failure.message.orEmpty().contains("executable is not installed"))
        }
        assertFalse(Files.exists(folder))
        runtime.close()
    }

    @Test
    fun `Windows extraction requires both runtime artifacts and cleans up after use`() = withHost("Windows 11") {
        val files = listOf("sing-box.exe", "libcronet.dll")
        val complete = files.all { javaClass.getResource("/native/singbox/windows-x86_64/$it") != null }
        if (!complete) {
            val failure = assertThrows(IOException::class.java) { BundledSingboxRuntime.extract() }
            assertEquals("A bundled sing-box runtime file is missing.", failure.message)
        } else {
            val runtime = BundledSingboxRuntime.extract()
            runtime.use {
                assertEquals("sing-box.exe", it.executable.fileName.toString())
                assertTrue(files.all { file -> Files.size(it.runtimeDirectory.resolve(file)) > 0 })
            }
            assertFalse(Files.exists(runtime.runtimeDirectory))
        }
    }

    @Test
    fun `controller rejection releases the extracted runtime before a replacement is admitted`() {
        val failure = IOException("controller rejected")
        var accepted = 0
        val controller = object : DesktopProxyRuntimeController {
            override val currentState = DesktopVpnController.State.STOPPED
            override fun markVerified() = false
            override fun stop() = currentState
            override fun connect(
                engine: DesktopProxyEngine,
                configJson: String,
                tunnelConfig: HevSocksTunnelConfig,
                routePlan: RoutePlan,
                privilegedProvider: HevPrivilegedProvider,
            ): DesktopVpnController.State {
                assertTrue(engine is SingboxDesktopProxyEngine)
                accepted++
                throw failure
            }
        }
        SingboxDesktopConnection(controller).use { connection ->
            repeat(2) {
                val result = connection.connectWithOutcome(profile())
                    .get(10, TimeUnit.SECONDS) as DesktopEngineStartOutcome.Failed
                assertTrue(result.cleanupComplete)
                assertSame(failure, connection.snapshot().diagnosticFailure)
                assertFalse(result.message.contains("controller rejected"))
            }
            assertEquals(2, accepted)
        }
    }

    @Test
    fun `unsupported routing and Windows controller failures use platform specific guidance`() {
        for ((host, hint) in listOf("Plan9" to "платформе", "Windows 11" to "Windows")) {
            withHost(host) {
                SingboxDesktopConnection { throw IOException("internal details") }.use { connection ->
                    val result = connection.connectWithOutcome(profile())
                        .get(5, TimeUnit.SECONDS) as DesktopEngineStartOutcome.Failed
                    assertTrue(result.cleanupComplete)
                    assertTrue(result.message.contains(hint))
                    assertFalse(result.message.contains("internal details"))
                    assertFalse(connection.markVerified())
                }
            }
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `bundled policy runner releases its target when the fake broker refuses TUN provisioning`() {
        val process = FakeBrokerProcess(startError = "TUN denied")
        val broker = LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            startupTimeoutMillis = 2000,
            defaultRequestTimeoutMillis = 2000,
        )
        val target = DesktopPolicyRuntimeTestTarget("masque", 24001, mutableListOf())
        broker.use {
            LinuxHelperSessionBroker.installClientForPackageSmoke(broker).use {
                SingboxPolicyTunRunner.extractBundled().use { runner ->
                    val policy = DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList())
                    val failure = runner.start(policy, listOf(target)) as SingboxPolicyTunRunner.State.Failed
                    assertTrue(failure.failure is RouteConfigurationException)
                    assertFalse(runner.hasPendingCleanup())
                }
                val starts = process.requestBytes.toByteArray().toString(Charsets.UTF_8)
                    .lineSequence()
                    .filter(String::isNotBlank)
                    .map(::JSONObject)
                    .filter { it.getString("operation") == "start" }
                    .toList()
                assertEquals("singbox-tun", starts.single().getJSONObject("payload").getString("mode"))
                assertEquals(1, target.closeCount.get())
            }
        }
    }

    private fun withHost(os: String, action: () -> Unit) {
        val previous = System.getProperty("os.name")
        val architecture = System.getProperty("os.arch")
        try {
            System.setProperty("os.name", os)
            System.setProperty("os.arch", "amd64")
            action()
        } finally {
            System.setProperty("os.name", previous)
            System.setProperty("os.arch", architecture)
        }
    }
}
