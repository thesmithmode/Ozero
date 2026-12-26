package ru.ozero.desktop

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performSemanticsAction
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.fptn.FptnDesktopConnection
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopHostAdapter
import ru.ozero.desktop.engines.urnetwork.UrnetworkTunnelFactory
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan

@OptIn(ExperimentalTestApi::class)
internal class MainOfflineFallbackTest : MainOrchestrationFixture() {
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `automatic fallback after FPTN failure only considers URnetwork with saved consent`(accepted: Boolean) {
        saveLocalFptnToken()
        val preferences = DesktopUserPreferences(
            engineAutoPriority = listOf("FPTN", "URNETWORK"),
            urNetworkTermsAccepted = accepted,
        )
        DesktopPreferencesStore().save(preferences)
        val starts = AtomicInteger()
        val fptn = FptnDesktopConnection.forTesting(runnerStarter = { _, _, _, _, _ ->
            starts.incrementAndGet()
            throw IOException("FPTN server could not be reached")
        })
        val host = UrnetworkDesktopHostAdapter(
            home, "test",
            routeConfigurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable = error("Unexpected route activation")
            },
            tunnelFactory = UrnetworkTunnelFactory { throw IOException("offline URnetwork tunnel") },
            endpointResolver = { error("Unexpected endpoint lookup") },
        )
        val ur = UrnetworkDesktopConnection(host)
        val routing = desktopPolicyTestStore()
        val policy = DesktopPolicyRuntime(routing)
        app(
            fixture = DesktopAppTestFixture(
                home, routingPolicyStore = routing, fptnConnection = fptn, urNetworkConnection = ur,
                policyRuntime = policy,
            ),
        ) { fixture ->
            val failure = when {
                !accepted -> "Не удалось подключиться к серверу FPTN."
                System.getProperty("os.name").startsWith("Linux", true) ->
                    "Linux URnetwork requires the privileged TUN lease helper"
                else -> "offline URnetwork tunnel"
            }
            onNodeWithContentDescription("Подключить VPN").performSemanticsAction(SemanticsActions.OnClick)
            awaitState { fixture.logStore.readRecent().any { "Не удалось подключиться: $failure" in it } }
            assertEquals(1, starts.get())
            assertEquals(
                if (accepted) UrnetworkDesktopConnection.State.FAILED else UrnetworkDesktopConnection.State.STOPPED,
                ur.snapshot().state,
            )
            assertFalse(ur.snapshot().cleanupPending)
            assertNull(policy.currentPolicySession)
            awaitState { onAllNodesWithContentDescription("Подключить VPN").fetchSemanticsNodes().size == 1 }
            onNodeWithContentDescription("Подключить VPN").performSemanticsAction(SemanticsActions.OnClick)
            awaitState { starts.get() == 2 }
            awaitState { fixture.logStore.readRecent().count { "Не удалось подключиться: $failure" in it } >= 2 }
            assertFalse(ur.snapshot().cleanupPending)
            assertNull(policy.currentPolicySession)
            assertEquals(preferences, DesktopPreferencesStore().load())
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["OPERA", "MASQUE", "SINGBOX"])
    fun `configured manual engine cannot take ownership after classifier shutdown`(engine: String) {
        val group = cachedSource("Offline")
        val settings = DesktopUserPreferences(
            manualEngineId = engine,
            ipv6Enabled = true,
            selectedServerId = if (engine == "SINGBOX") "sb-${group.profiles.first().id}" else null,
            lastEngineId = if (engine == "SINGBOX") "singbox" else null,
            operaServerAddress = if (engine == "OPERA") "offline.example,192.0.2.7:443" else null,
        )
        when (engine) {
            "SINGBOX" -> DesktopSubscriptionStore().save(listOf(group))
            "MASQUE" -> saveLocalMasqueProfile()
        }
        DesktopPreferencesStore().save(settings)
        val runtime = DesktopPolicyRuntime(desktopPolicyTestStore())
        assertTrue(runtime.stopAndClose())
        app(fixture = DesktopAppTestFixture(home, policyRuntime = runtime)) { fixture ->
            onNodeWithContentDescription("Подключить VPN").performSemanticsAction(SemanticsActions.OnClick)
            awaitState {
                fixture.logStore.readRecent().any {
                    "Не удалось подключиться" in it ||
                        "Протокол не запустился: состояние сеанса изменилось." in it
                }
            }
            assertEquals(DesktopVpnController.State.STOPPED, runtime.snapshot().state)
            assertTrue(runtime.snapshot().liveEngineIds.isEmpty())
            assertEquals(settings, DesktopPreferencesStore().load())
        }
    }
}
