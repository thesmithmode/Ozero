package ru.ozero.desktop.vpn.core

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.forwarder.HevPrivilegedProvider
import ru.ozero.desktop.vpn.forwarder.HevProcessHandle
import ru.ozero.desktop.vpn.forwarder.HevRuntimeIdentity
import ru.ozero.desktop.vpn.forwarder.HevRuntimePlatform
import ru.ozero.desktop.vpn.forwarder.HevSocksTunnelConfig
import ru.ozero.desktop.vpn.routing.DesktopRoutePlanFactory
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan

class DesktopVpnReconnectOwnershipTest {
    @Test
    fun `late verification cannot certify a stopped HEV while its exit notification is pending`() {
        val events = mutableListOf<String>()
        val exit = CompletableFuture<Int>()
        var running = true
        val provider = HevPrivilegedProvider {
            object : HevProcessHandle {
                override val onExit: CompletionStage<Int> = exit
                override fun isAlive() = running
                override fun awaitExit(timeoutMillis: Long) = !running
                override fun exitCodeOrNull() = if (running) null else 17
                override fun close() {
                    events += "hev"
                }
            }
        }
        val config = HevSocksTunnelConfig(startupGraceMillis = 0)
        val plan = DesktopRoutePlanFactory.create(config, listOf("192.0.2.1"))
        val routes = object : RouteConfigurator {
            override fun activate(plan: RoutePlan) = AutoCloseable { events += "route" }
        }
        DesktopVpnController(routes, ::runtimeIdentity).use { controller ->
            val engine = recordingEngine("proxy", events)
            val state = controller.connect(engine, "{}", config, plan, provider)
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, state)
            running = false

            assertFalse(controller.markVerified())
            exit.complete(17)
            assertEquals(DesktopVpnController.State.FAILED, controller.state)
            assertEquals(listOf("proxy"), events)
            assertEquals(DesktopVpnController.State.STOPPED, controller.stop())
            assertEquals(listOf("proxy", "hev", "route"), events)
        }
    }

    @Test
    fun `late close of old chain handle leaves replacement sessions running`() {
        val events = mutableListOf<String>()
        val chain = DesktopProxyChainEngine(
            recordingEngine("head", events),
            recordingEngine("tail", events),
            "{}",
            """{"outbounds":[{"type":"vless","server":"proxy.example"}]}""",
        )
        val first = chain.start("{}")
        chain.close()
        val replacement = chain.start("{}")

        first.close()
        assertEquals(listOf("tail", "head"), events)
        replacement.close()
        assertEquals(listOf("tail", "head", "tail", "head"), events)
    }

    private fun recordingEngine(name: String, events: MutableList<String>) = object : DesktopProxyEngine {
        override val id = name
        override fun start(configJson: String) = ProxyEngineSession("127.0.0.1", 10801) { events += name }
    }

    private fun runtimeIdentity(): HevRuntimeIdentity =
        if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
            HevRuntimeIdentity("2.20.0", HevRuntimePlatform.WINDOWS_X86_64, "0".repeat(64), "1".repeat(64))
        } else {
            HevRuntimeIdentity("2.20.0-ozero.1", HevRuntimePlatform.LINUX_X86_64, "0".repeat(64), null)
        }
}
