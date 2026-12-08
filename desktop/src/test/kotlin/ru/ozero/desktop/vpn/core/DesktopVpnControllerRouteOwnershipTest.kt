package ru.ozero.desktop.vpn.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.forwarder.HevPrivilegedProvider
import ru.ozero.desktop.vpn.forwarder.HevProcessHandle
import ru.ozero.desktop.vpn.forwarder.HevRuntimeIdentity
import ru.ozero.desktop.vpn.forwarder.HevRuntimePlatform
import ru.ozero.desktop.vpn.forwarder.HevSocksTunnelConfig
import ru.ozero.desktop.vpn.routing.DesktopRoutePlanFactory
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.atomic.AtomicInteger

class DesktopVpnControllerRouteOwnershipTest {
    @Test
    fun `controller does not activate routes already owned by privileged tunnel process`() {
        val routeActivations = AtomicInteger()
        val configurator = object : RouteConfigurator {
            override fun activate(plan: RoutePlan): AutoCloseable {
                routeActivations.incrementAndGet()
                return AutoCloseable {}
            }
        }
        val tunnelConfig = HevSocksTunnelConfig()
        val routePlan = DesktopRoutePlanFactory.create(tunnelConfig, listOf("1.1.1.1"))
        val process = RouteOwningHevProcess()
        val provider = HevPrivilegedProvider { process }
        val engine = object : DesktopProxyEngine {
            override val id: String = "route-ownership-test"

            override fun start(configJson: String): ProxyEngineSession = ProxyEngineSession(
                host = "127.0.0.1",
                port = 1080,
            ) { }
        }
        val controller = DesktopVpnController(configurator, ::testRuntimeIdentity)

        try {
            assertEquals(
                DesktopVpnController.State.ACTIVE_UNVERIFIED,
                controller.connect(engine, "{}", tunnelConfig, routePlan, provider),
            )
            assertEquals(0, routeActivations.get())
        } finally {
            controller.close()
        }
    }

    private class RouteOwningHevProcess : HevProcessHandle {
        private val exit = CompletableFuture<Int>()

        override val onExit: CompletionStage<Int> = exit
        override val ownsRoutePlan: Boolean = true

        override fun isAlive(): Boolean = !exit.isDone

        override fun awaitExit(timeoutMillis: Long): Boolean = false

        override fun exitCodeOrNull(): Int? = null

        override fun close() {
            exit.complete(0)
        }
    }

    private fun testRuntimeIdentity(): HevRuntimeIdentity =
        if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
            HevRuntimeIdentity(
                version = "2.20.0",
                platform = HevRuntimePlatform.WINDOWS_X86_64,
                executableSha256 = "0".repeat(64),
                wintunDllSha256 = "1".repeat(64),
            )
        } else {
            HevRuntimeIdentity(
                version = "2.20.0-ozero.1",
                platform = HevRuntimePlatform.LINUX_X86_64,
                executableSha256 = "0".repeat(64),
                wintunDllSha256 = null,
            )
        }
}
