package ru.ozero.desktop

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.fptn.FptnDesktopConnection
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.settings.DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.vpn.core.DesktopVpnController

@OptIn(ExperimentalTestApi::class)
internal class MainEngineSwitchLifecycleTest : MainOrchestrationFixture() {
    @Test
    fun `switching to FPTN releases WARP and failed startup can be retried`() {
        saveLocalFptnToken()
        DesktopPreferencesStore().save(DesktopUserPreferences(manualEngineId = "WARP"))
        val events = CopyOnWriteArrayList<String>()
        val warp = DesktopWarpConnection(startupOutcomeProvider = { _, _ ->
            DesktopWarpConnection.StartupOutcome.Started(AutoCloseable { events += "warp closed" })
        })
        val fptn = FptnDesktopConnection.forTesting(runnerStarter = { _, server, _, _, mode ->
            events += "${server.host}:$mode"
            throw IOException("FPTN authentication failed")
        })
        val fixture = DesktopAppTestFixture(
            home, routingPolicyStore = desktopPolicyTestStore(), warpConnection = warp, fptnConnection = fptn,
        )
        app(fixture = fixture) {
            val slot = localWarpSlot("Switch")
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                warp.connect(slot.profile, slot.name).get(5, TimeUnit.SECONDS),
            )
            awaitActiveWarp(warp, fixture.logStore)
            click(onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}FPTN"))
            var connectButtonCount = -1
            try {
                awaitState {
                    fptn.snapshot().state == DesktopVpnController.State.FAILED &&
                        !fptn.snapshot().operationPending &&
                        onAllNodesWithContentDescription("Подключить VPN").fetchSemanticsNodes().size
                            .also { connectButtonCount = it } == 1
                }
            } catch (failure: TimeoutException) {
                val fptnSnapshot = fptn.snapshot()
                val warpSnapshot = warp.snapshot()
                throw AssertionError(
                    "Engine switch timed out: fptnState=${fptnSnapshot.state}, " +
                        "fptnPending=${fptnSnapshot.operationPending}, warpState=${warpSnapshot.state}, " +
                        "warpSessionPresent=${warpSnapshot.sessionPresent}, " +
                        "warpClosed=${events.count { it == "warp closed" }}, events=${events.size}, " +
                        "connectButtons=$connectButtonCount",
                    failure,
                )
            }
            assertEquals(listOf("warp closed", "node.example:EGRESS_ONLY"), events.toList())
            assertFalse(warp.snapshot().sessionPresent)
            assertEquals(DesktopWarpConnection.State.STOPPED, warp.snapshot().state)
            assertEquals("Проверьте токен и выбранный сервер FPTN.", fptn.snapshot().errorMessage)
            onNodeWithContentDescription("Подключить VPN").assertIsEnabled()
            click(onNodeWithContentDescription("Подключить VPN"))
            awaitState {
                events.size == 3 &&
                    fptn.snapshot().state == DesktopVpnController.State.FAILED &&
                    !fptn.snapshot().operationPending &&
                    onAllNodesWithContentDescription("Подключить VPN").fetchSemanticsNodes().size == 1
            }
            assertEquals(
                listOf("warp closed", "node.example:EGRESS_ONLY", "node.example:EGRESS_ONLY"),
                events.toList(),
            )
            assertEquals("Проверьте токен и выбранный сервер FPTN.", fptn.snapshot().errorMessage)
            assertFalse(warp.snapshot().sessionPresent)
        }
    }

    private fun ComposeUiTest.awaitActiveWarp(warp: DesktopWarpConnection, logStore: DesktopLogStore) {
        awaitState {
            val actual = warp.snapshot()
            val observed = renderedState.warpConnectionSnapshot
            actual.isActiveSession() &&
                observed.isActiveSession() &&
                actual.errorMessage == observed.errorMessage &&
                onAllNodes(hasContentDescription("Отключить VPN") and isEnabled()).fetchSemanticsNodes().size == 1
        }
        awaitState {
            val observed = renderedState.warpConnectionSnapshot
            val message = observed.errorMessage ?: if (observed.diagnosticFailure != null) {
                "WARP connection failed"
            } else {
                observed.state.name
            }
            val expected = DesktopLogStore.sanitizeForDisplay(message)
            logStore.readRecent().any { it.endsWith("[WARP] $expected") }
        }
    }

    private fun DesktopWarpConnection.Snapshot.isActiveSession(): Boolean =
        state == DesktopWarpConnection.State.ACTIVE_UNVERIFIED && sessionPresent && !operationPending

    @Test
    fun `home cancellation releases pending FPTN startup and a new attempt has independent errors`() {
        saveLocalFptnToken()
        DesktopPreferencesStore().save(
            DesktopUserPreferences(manualEngineId = "FPTN"),
        )
        val release = CountDownLatch(1)
        val starts = AtomicInteger()
        val fptn = FptnDesktopConnection.forTesting(runnerStarter = { _, _, _, _, _ ->
            if (starts.incrementAndGet() == 1) check(release.await(15, TimeUnit.SECONDS))
            throw IOException("FPTN server could not be reached")
        })
        app(
            fixture = DesktopAppTestFixture(home, routingPolicyStore = desktopPolicyTestStore(), fptnConnection = fptn),
        ) { fixture ->
            try {
                click(onNodeWithContentDescription("Подключить VPN"))
                awaitState { starts.get() == 1 }
                click(onNodeWithContentDescription("Отменить подключение"))
            } finally {
                release.countDown()
            }
            awaitState {
                !fptn.snapshot().operationPending &&
                    onAllNodesWithContentDescription("Подключить VPN").fetchSemanticsNodes().size == 1
            }
            assertEquals(DesktopVpnController.State.STOPPED, fptn.snapshot().state)
            assertEquals(null, fptn.snapshot().diagnosticFailure)
            click(onNodeWithContentDescription("Подключить VPN"))
            awaitState { fixture.logStore.readRecent().any { "Не удалось подключиться к серверу FPTN." in it } }
            assertEquals(2, starts.get())
            assertEquals(DesktopVpnController.State.FAILED, fptn.snapshot().state)
            assertTrue(fptn.snapshot().diagnosticFailure is IOException)
        }
    }

    @Test
    fun `a missing subscription chain node stops manual startup before any tunnel is created`() {
        val group = cachedSource("Primary")
        DesktopSubscriptionStore().save(listOf(group))
        val preferences = DesktopUserPreferences(
            lastEngineId = "singbox",
            manualEngineId = "SINGBOX",
            selectedServerId = "sb-${group.profiles.first().id}",
            singboxChainProfileIds = listOf("0".repeat(64)),
        )
        DesktopPreferencesStore().save(preferences)
        app { fixture ->
            click(onNodeWithContentDescription("Подключить VPN"))
            awaitState {
                fixture.logStore.readRecent().any { "один из узлов цепочки больше недоступен" in it }
            }
            assertEquals(DesktopVpnController.State.STOPPED, fixture.connection.snapshot().state)
            assertEquals(preferences, DesktopPreferencesStore().load())
            assertEquals(listOf(group), DesktopSubscriptionStore().load())
        }
    }
}
