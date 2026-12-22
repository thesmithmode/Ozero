package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntimeTestTarget
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DesktopTrafficStatsStore
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException

@OptIn(ExperimentalTestApi::class)
internal class MainRecoveryEventsTest : MainOrchestrationFixture() {
    @Test
    fun `a failed sing-box attempt is logged once and home cancellation resets diagnostics for the next start`() {
        val profile = SingboxDesktopProfile.parse(
            """{"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":1080}],""" +
                """"outbounds":[{"type":"socks","server":"127.0.0.1","server_port":1080}]}""",
        )
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val starts = AtomicInteger()
        app(
            fixture = DesktopAppTestFixture(
                home,
                routingPolicyStore = desktopPolicyTestStore(),
                singboxEngineFactory = {
                    if (starts.incrementAndGet() == 2) {
                        entered.countDown()
                        check(release.await(15, TimeUnit.SECONDS))
                        throw IOException("Cancelled startup")
                    }
                    throw LinuxHelperBrokerException(
                        "Правила маршрутизации не подтверждены.",
                        errorCode = "ROUTING_POLICY_UNVERIFIED",
                    )
                },
            ),
        ) { fixture ->
            val connection = fixture.connection
            fun failureCount() = fixture.logStore.readRecent().count {
                "sing-box" in it && "failure: " in it && "LinuxHelperBrokerException" in it
            }
            val first = connection.connectWithOutcome(profile).get(5, TimeUnit.SECONDS)
            assertTrue(first is DesktopEngineStartOutcome.Failed && first.cleanupComplete)
            awaitState { failureCount() == 1 }
            val retry = connection.connectWithOutcome(profile)
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                awaitState { onAllNodesWithContentDescription("Отменить подключение").fetchSemanticsNodes().size == 1 }
                click(onNodeWithContentDescription("Отменить подключение"))
            } finally {
                release.countDown()
            }
            assertEquals(DesktopEngineStartOutcome.Cancelled, retry.get(5, TimeUnit.SECONDS))
            awaitState { fixture.logStore.readRecent().any { "sing-box" in it && "STOPPED" in it } }
            assertNull(connection.snapshot().diagnosticFailure)
            assertNull(connection.snapshot().errorMessage)
            assertEquals(1, failureCount())
            assertEquals(first, connection.connectWithOutcome(profile).get(5, TimeUnit.SECONDS))
            awaitState { failureCount() == 2 }
            assertTrue(DesktopTrafficStatsStore().load().isEmpty())
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["byedpi-singbox", "fptn"])
    fun `an unavailable route keeps its cleanup owner until home retries shutdown`(engine: String) {
        val events = CopyOnWriteArrayList<String>()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val runtime = DesktopPolicyRuntime(desktopPolicyTestStore()) {
            entered.countDown()
            check(release.await(15, TimeUnit.SECONDS))
            throw IOException("Не удалось применить правила маршрутизации.")
        }
        val target = DesktopPolicyRuntimeTestTarget(engine, 24001, events, failFirstClose = true)
        app(fixture = DesktopAppTestFixture(home, policyRuntime = runtime)) { fixture ->
            val result = runtime.startTargets(listOf(target), false)
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                awaitState { onAllNodesWithContentDescription("Отменить подключение").fetchSemanticsNodes().size == 1 }
            } finally {
                release.countDown()
            }
            val failure = result.get(5, TimeUnit.SECONDS) as DesktopProxyConnection.StartOutcome.Failed
            assertFalse(failure.cleanupComplete)
            assertEquals(1, target.closeCount.get())
            awaitState { fixture.logStore.readRecent().any { engine in it && "IOException" in it } }
            awaitState { onAllNodesWithContentDescription("Отключить VPN").fetchSemanticsNodes().size == 1 }
            click(onNodeWithContentDescription("Отключить VPN"))
            awaitState { runtime.snapshot().state == DesktopVpnController.State.STOPPED }
            assertTrue(DesktopTrafficStatsStore().load().isEmpty())
        }
        assertEquals(listOf("target:$engine", "target:$engine"), events.toList())
    }

    @Test
    fun `disconnect from home closes the current standalone WARP session and allows a second session`() {
        val slot = localWarpSlot("Reconnect")
        val closed = AtomicInteger()
        val warp = DesktopWarpConnection(startupOutcomeProvider = { _, _ ->
            DesktopWarpConnection.StartupOutcome.Started(AutoCloseable { closed.incrementAndGet() })
        })
        app(fixture = DesktopAppTestFixture(home, warpConnection = warp)) {
            repeat(2) { index ->
                assertEquals(
                    DesktopWarpConnection.StartupAttemptResult.Active,
                    warp.connect(slot.profile, slot.name).get(5, TimeUnit.SECONDS),
                )
                assertTrue(warp.markVerified())
                awaitState { onAllNodesWithContentDescription("Отключить VPN").fetchSemanticsNodes().size == 1 }
                click(onNodeWithContentDescription("Отключить VPN"))
                awaitState { onAllNodesWithContentDescription("Подключить VPN").fetchSemanticsNodes().size == 1 }
                assertEquals(index + 1, closed.get())
                assertEquals(DesktopWarpConnection.State.STOPPED, warp.snapshot().state)
            }
        }
        assertEquals(2, closed.get())
    }
}
