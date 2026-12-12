package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntimeTestTarget
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController

@OptIn(ExperimentalTestApi::class)
internal class MainOfflineCancellationTest : MainOrchestrationFixture() {
    @ParameterizedTest
    @ValueSource(strings = ["warp", "fptn", "byedpi-singbox", "urnetwork", "singbox"])
    fun `home cancels a classifier startup initiated outside auto connect and releases the target`(engine: String) {
        val starting = CountDownLatch(1)
        val release = CountDownLatch(1)
        val runtime = DesktopPolicyRuntime(DesktopRoutingPolicyStore()) {
            starting.countDown()
            release.await(20, TimeUnit.SECONDS)
            error("Startup should have been interrupted")
        }
        val events = CopyOnWriteArrayList<String>()
        val target = DesktopPolicyRuntimeTestTarget(engine, 24001, events)
        app(fixture = DesktopAppTestFixture(home, policyRuntime = runtime)) {
            val result = runtime.startTargets(listOf(target), false)
            try {
                assertTrue(starting.await(5, TimeUnit.SECONDS))
                awaitState { onAllNodesWithContentDescription("Отменить подключение").fetchSemanticsNodes().size == 1 }
                click(onNodeWithContentDescription("Отменить подключение"))
                assertEquals(DesktopProxyConnection.StartOutcome.Cancelled, result.get(5, TimeUnit.SECONDS))
            } finally {
                release.countDown()
            }
            awaitState { onAllNodesWithContentDescription("Подключить VPN").fetchSemanticsNodes().size == 1 }
            assertEquals(DesktopVpnController.State.STOPPED, runtime.snapshot().state)
            assertNull(runtime.snapshot().diagnosticFailure)
            assertNull(runtime.snapshot().engineId)
        }
        assertEquals(listOf("target:$engine"), events.toList())
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `URnetwork fallback changes manual selection and consent together only after a successful write`(
        accepted: Boolean,
    ) {
        val initial = DesktopUserPreferences(
            manualEngineId = "FPTN",
            engineAutoPriority = listOf("WARP", "URNETWORK"),
            urNetworkTermsAccepted = accepted,
        )
        val store = DesktopPreferencesStore()
        store.save(initial)
        app(SettingsDestination.AutoMode) {
            val button = if (accepted) "Выбрать Авто" else "Условия URnetwork и выбор Авто"
            if (!accepted) {
                click(button)
                click("Отмена")
                onNodeWithText("Условия URnetwork").assertDoesNotExist()
                assertEquals(initial, store.load())
                click(button)
            }
            val confirm = if (accepted) onNodeWithText(button) else onNodeWithTag("urnetwork_accept_terms")
            blockWrites(DesktopPaths.current.preferences()) {
                click(confirm)
                if (accepted) {
                    onNodeWithText("Не удалось сохранить режим Авто.").assertExists()
                } else {
                    onNodeWithText("Условия URnetwork").assertExists()
                    onNodeWithText("Не удалось сохранить подтверждение условий.").assertExists()
                }
            }
            assertEquals(initial, store.load())
            click(confirm)
            onNodeWithText(button).assertDoesNotExist()
            onNodeWithText("Условия URnetwork").assertDoesNotExist()
            assertEquals(initial.copy(manualEngineId = null, urNetworkTermsAccepted = true), store.load())
        }
    }
}
