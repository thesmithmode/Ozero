package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithContentDescription
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntimeTestTarget
import ru.ozero.desktop.engines.singbox.desktopPolicyRuntimeFakeRunner
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopHostAdapter
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopRuntimeSession
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController

@OptIn(ExperimentalTestApi::class)
internal class MainActiveSessionTest : MainOrchestrationFixture() {
    @Test
    fun `home keeps URnetwork ownership on failed disconnect and retries the same session`() {
        val closes = AtomicInteger()
        val exit = CompletableFuture<Throwable>()
        val connection = UrnetworkDesktopConnection(UrnetworkDesktopHostAdapter(home, "test")) { consent ->
            check(consent)
            object : UrnetworkDesktopRuntimeSession {
                override fun isReady() = true
                override fun exitSignal() = exit
                override fun close() {
                    if (closes.incrementAndGet() == 1) throw IOException("Ошибка остановки URnetwork")
                }
            }
        }
        assertEquals(UrnetworkDesktopConnection.ConnectResult.CONNECTED, connection.connect(true))
        assertTrue(connection.markVerified())
        app(fixture = DesktopAppTestFixture(home, urNetworkConnection = connection)) {
            click(onNodeWithContentDescription("Отключить VPN"))
            awaitState { connection.snapshot().state == UrnetworkDesktopConnection.State.FAILED }
            assertTrue(connection.snapshot().cleanupPending)
            assertEquals("Ошибка остановки URnetwork", connection.snapshot().failure)
            settle()
            click(onNodeWithContentDescription("Отключить VPN"))
            awaitState { connection.snapshot().state == UrnetworkDesktopConnection.State.STOPPED }
            assertFalse(connection.snapshot().cleanupPending)
        }
        assertEquals(2, closes.get())
    }

    @ParameterizedTest
    @ValueSource(strings = ["masterdns", "masque", "warp", "urnetwork", "fptn", "byedpi-singbox"])
    fun `disconnect releases classifier routes and the selected target exactly once`(engine: String) {
        val events = CopyOnWriteArrayList<String>()
        val runtime = DesktopPolicyRuntime(DesktopRoutingPolicyStore()) { desktopPolicyRuntimeFakeRunner(home, events) }
        val target = DesktopPolicyRuntimeTestTarget(engine, 24001, events)
        val fixture = DesktopAppTestFixture(home, policyRuntime = runtime)
        val destination = if (engine == "masterdns") SettingsDestination.MasterDns else null
        val outcome = runtime.startTargets(listOf(target), false).get(5, TimeUnit.SECONDS)
        assertTrue(outcome is DesktopProxyConnection.StartOutcome.Started)
        assertTrue(runtime.markVerified())
        app(destination, fixture) {
            if (destination != null) {
                click("Отключить MasterDNS")
            } else {
                click(onNodeWithContentDescription("Отключить VPN"))
            }
            awaitState { runtime.snapshot().state == DesktopVpnController.State.STOPPED }
            assertEquals(1, target.closeCount.get())
            assertEquals(1, events.count { it == "routes:close" })
            assertEquals(1, events.count { it == "process:stop" })
        }
        assertEquals(1, target.closeCount.get())
    }
}
