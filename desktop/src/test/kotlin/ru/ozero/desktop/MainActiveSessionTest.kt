package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntimeTestTarget
import ru.ozero.desktop.engines.singbox.desktopPolicyRuntimeFakeRunner
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopHostAdapter
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopRuntimeSession
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException

@OptIn(ExperimentalTestApi::class)
internal class MainActiveSessionTest : MainOrchestrationFixture() {
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `home disconnect failure is safe and follows language changes`(brokerFailure: Boolean) {
        val closes = AtomicInteger()
        val failure = if (brokerFailure) {
            LinuxHelperBrokerException(
                "PRIVATE_MARKER", errorCode = "ROUTE_CONFLICT",
                conflictInterface = "private0", conflictOwner = "PRIVATE_MARKER",
            )
        } else {
            IllegalStateException("Частное имя PRIVATE_MARKER")
        }
        val exit = CompletableFuture<Throwable>()
        val connection = UrnetworkDesktopConnection(UrnetworkDesktopHostAdapter(home, "test")) {
            object : UrnetworkDesktopRuntimeSession {
                override fun isReady() = true
                override fun exitSignal() = exit
                override fun close() {
                    if (closes.incrementAndGet() == 1) throw failure
                }
            }
        }
        assertEquals(UrnetworkDesktopConnection.ConnectResult.CONNECTED, connection.connect())
        assertTrue(connection.markVerified())
        app(fixture = DesktopAppTestFixture(home, urNetworkConnection = connection)) {
            runOnIdle { renderedState.userPreferences = renderedState.userPreferences.copy(languageTag = "ru") }
            click(onNodeWithContentDescription("Отключить VPN"))
            awaitState {
                runOnIdle {
                    renderedState.urNetworkSnapshot.state == UrnetworkDesktopConnection.State.FAILED &&
                        renderedState.profileError == "Не удалось отключить URnetwork."
                }
            }
            assertEquals(1, closes.get())
            assertSame(failure, connection.snapshot().diagnosticFailure)
            assertTrue(connection.snapshot().cleanupPending)
            onNodeWithText("Ошибка").assertIsDisplayed()
            onNodeWithText("PRIVATE_MARKER", substring = true).assertDoesNotExist()
            runOnIdle { renderedState.userPreferences = renderedState.userPreferences.copy(languageTag = "en") }
            runOnIdle { assertEquals("Could not disconnect URnetwork.", renderedState.profileError) }
            onNodeWithText("Error").assertIsDisplayed()
            onNodeWithText("PRIVATE_MARKER", substring = true).assertDoesNotExist()
        }
        assertEquals(2, closes.get())
        assertEquals(UrnetworkDesktopConnection.State.STOPPED, connection.snapshot().state)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `home disconnects the standalone owner even after a different policy engine failed`(failedAttempt: Boolean) {
        val policy = DesktopPolicyRuntime(desktopPolicyTestStore()) { throw IOException("Policy unavailable") }
        if (failedAttempt) {
            val target = DesktopPolicyRuntimeTestTarget("byedpi-singbox", 24001, mutableListOf())
            val result = policy.startTargets(listOf(target), false).get(5, TimeUnit.SECONDS)
            assertTrue((result as DesktopProxyConnection.StartOutcome.Failed).cleanupComplete)
            assertEquals(1, target.closeCount.get())
        }
        val closes = AtomicInteger()
        val exit = CompletableFuture<Throwable>()
        val connection = UrnetworkDesktopConnection(UrnetworkDesktopHostAdapter(home, "test")) {
            object : UrnetworkDesktopRuntimeSession {
                override fun isReady() = true
                override fun exitSignal() = exit
                override fun close() {
                    if (closes.incrementAndGet() == 1) throw IOException("Ошибка остановки URnetwork")
                }
            }
        }
        assertEquals(UrnetworkDesktopConnection.ConnectResult.CONNECTED, connection.connect())
        assertTrue(connection.markVerified())
        app(fixture = DesktopAppTestFixture(home, policyRuntime = policy, urNetworkConnection = connection)) {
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
    @ValueSource(strings = ["masque", "warp", "urnetwork", "fptn", "byedpi-singbox"])
    fun `disconnect releases classifier routes and the selected target exactly once`(engine: String) {
        val events = CopyOnWriteArrayList<String>()
        val runtime = DesktopPolicyRuntime(desktopPolicyTestStore()) { desktopPolicyRuntimeFakeRunner(home, events) }
        val target = DesktopPolicyRuntimeTestTarget(engine, 24001, events)
        val fixture = DesktopAppTestFixture(home, policyRuntime = runtime)
        val outcome = runtime.startTargets(listOf(target), false).get(5, TimeUnit.SECONDS)
        assertTrue(outcome is DesktopProxyConnection.StartOutcome.Started)
        assertTrue(runtime.markVerified())
        app(fixture = fixture) {
            click(onNodeWithContentDescription("Отключить VPN"))
            awaitState { runtime.snapshot().state == DesktopVpnController.State.STOPPED }
            assertEquals(1, target.closeCount.get())
            assertEquals(1, events.count { it == "routes:close" })
            assertEquals(1, events.count { it == "process:stop" })
        }
        assertEquals(1, target.closeCount.get())
    }
}
