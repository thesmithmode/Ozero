package ru.ozero.desktop

import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.InternalComposeApi
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.tooling.CompositionData
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.byedpi.ByeDpiDesktopSupport
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopHostAdapter
import ru.ozero.desktop.engines.urnetwork.UrnetworkTunnelFactory
import ru.ozero.desktop.engines.warp.DesktopWarpAutoConfig
import ru.ozero.desktop.engines.warp.DesktopWarpPlatform
import ru.ozero.desktop.engines.warp.DesktopWarpRegistrationTransport
import ru.ozero.desktop.engines.warp.DesktopWarpRuntimeState
import ru.ozero.desktop.engines.warp.DesktopWarpRuntimeSupport
import ru.ozero.desktop.settings.DesktopAppMode
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.vpn.core.DesktopAutoConnectCoordinator
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan

@EnabledOnOs(OS.LINUX)
@OptIn(ExperimentalTestApi::class, InternalComposeApi::class)
internal class MainLinuxFirstRunTest : MainOrchestrationFixture() {
    private val scroll = ScrollState(0)
    private val registrations = AtomicInteger()

    @BeforeEach
    fun requireIsolatedPlatform() {
        assumeTrue(UrnetworkDesktopHostAdapter.isSupportedPlatform())
        assumeFalse(ByeDpiDesktopSupport.currentCapabilities().availableForFullTunnel)
    }

    private fun session(
        ready: Boolean,
        first: Boolean,
        scenario: ComposeUiTest.(DesktopAppTestFixture) -> Unit,
    ) {
        val onboarding = shouldShowDesktopOnboarding { false }
        assertEquals(first, onboarding)
        val support = DesktopWarpRuntimeSupport(
            state = if (ready) DesktopWarpRuntimeState.CONNECT_READY else DesktopWarpRuntimeState.PROFILE_IMPORT_ONLY,
            platform = DesktopWarpPlatform.LINUX_X64,
            missingRequirements = if (ready) emptyList() else listOf("offline helper"),
            connectionUnavailableReason = if (ready) "" else "offline helper",
        )
        val host = UrnetworkDesktopHostAdapter(
            home, "test",
            routeConfigurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable = error("Unexpected route activation")
            },
            tunnelFactory = UrnetworkTunnelFactory { error("Unexpected tunnel") },
            endpointResolver = { error("Unexpected endpoint lookup") },
        )
        DesktopAppTestFixture(home, urNetworkConnection = UrnetworkDesktopConnection(host)).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                lateinit var data: CompositionData
                setContent {
                    data = currentComposer.compositionData
                    fixture.Content(
                        initialOnboarding = onboarding,
                        warpRuntimeSupport = support,
                        settingsScrollState = scroll,
                    )
                }
                settle()
                runOnIdle {
                    val config = data.rememberedObjects().filterIsInstance<DesktopWarpAutoConfig>().distinct().single()
                    val offline = DesktopWarpRegistrationTransport { _, _, _ ->
                        registrations.incrementAndGet()
                        Result.failure(IOException("offline"))
                    }
                    val transport = DesktopWarpAutoConfig::class.java.getDeclaredField("transport")
                    transport.isAccessible = true
                    transport.set(config, offline)
                    check(transport.get(config) === offline)
                }
                scenario(fixture)
            }
        }
    }

    @Test
    fun `simple first run explains how to review the skipped alternative without changing consent`() {
        session(ready = false, first = true) { fixture ->
            click(onNodeWithTag("onboarding_skip"))
            val store = DesktopPreferencesStore()
            assertEquals(DesktopAppMode.SIMPLE, store.load().appMode)
            click(onNodeWithContentDescription("Подключить VPN"))
            awaitState { fixture.logStore.readRecent().any { "offline helper" in it } }
            settle()
            click(onNode(hasText("Подробнее", substring = true) and hasClickAction()))
            onNode(hasTestTag(HOME_ERROR_DETAILS_MESSAGE_TEST_TAG) and hasText("offline helper", substring = true))
                .assertExists()
            onNode(
                hasTestTag(HOME_ERROR_DETAILS_MESSAGE_TEST_TAG) and hasText("Настройки → URnetwork", substring = true),
            )
                .assertExists()
            click("Закрыть")
            click("Настройки")
            scrollSettingsPageToTarget(scroll, DesktopSettingsNavTestTags.URNETWORK)
            click(onNodeWithTag(DesktopSettingsNavTestTags.URNETWORK))
            click("Просмотреть и принять")
            assertFalse(store.load().urNetworkTermsAccepted)
            click(onNodeWithTag("urnetwork_accept_terms"))
            assertTrue(store.load().urNetworkTermsAccepted)
            assertNull(store.load().manualEngineId)
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `fresh Auto skips unavailable WARP and tries URnetwork only after consent across restart`(ready: Boolean) {
        val preferences = DesktopPreferencesStore()
        val leaseFailure = "Linux URnetwork requires the privileged TUN lease helper"
        session(ready, first = true) { fixture ->
            repeat(3) {
                awaitState { onAllNodes(hasTestTag("onboarding_next") and isEnabled()).fetchSemanticsNodes().size == 1 }
                click(onNodeWithTag("onboarding_next"))
            }
            awaitState { onAllNodes(hasTestTag("onboarding_finish") and isEnabled()).fetchSemanticsNodes().size == 1 }
            click(onNodeWithTag("onboarding_mode_expert"))
            click(onNodeWithTag("onboarding_finish"))
            val before = preferences.load()
            assertEquals(DesktopAppMode.EXPERT, before.appMode)
            assertNull(before.manualEngineId)
            assertEquals(listOf("WARP", "URNETWORK"), before.engineAutoPriority.take(2))
            assertFalse(before.urNetworkTermsAccepted)
            assertEquals(0, registrations.get())
            click(onNodeWithContentDescription("Подключить VPN"))
            awaitState { fixture.logStore.readRecent().any { "Не удалось подключиться" in it } }
            assertEquals(ready, registrations.get() > 0)
            assertFalse(fixture.logStore.readRecent().any { leaseFailure in it })
            runOnIdle { fixture.navigationState.openHomeDestination(SettingsDestination.AutoMode) }
            settle()
            click("Условия URnetwork и выбор Авто")
            click(onNodeWithTag("urnetwork_accept_terms"))
            assertEquals(before.copy(urNetworkTermsAccepted = true), preferences.load())
        }
        registrations.set(0)
        session(ready, first = false) { fixture ->
            assertTrue(preferences.load().urNetworkTermsAccepted)
            repeat(2) { attempt ->
                click(onNodeWithContentDescription("Подключить VPN"))
                awaitState {
                    fixture.logStore.readRecent().count {
                        "Не удалось подключиться: $leaseFailure" in it
                    } > attempt
                }
                settle()
                onNodeWithContentDescription("Подключить VPN").assertExists()
            }
            assertEquals(ready, registrations.get() > 0)
            val saved = preferences.load()
            assertNull(saved.manualEngineId)
            assertTrue(saved.urNetworkTermsAccepted)

            // Exercise the same coordinator after recovery, without provisioning a real TUN or contacting the SDK.
            val available = DesktopEngineReadiness(warpSupported = ready, urNetworkSupported = true)
            val attempts = mutableListOf<String>()
            val result = fixture.autoConnectCoordinator.connect(
                priority = saved.engineAutoPriority,
                eligible = available::isAvailable,
                allowFallback = saved.manualEngineId == null,
                start = { engine ->
                    attempts += engine
                    CompletableFuture.completedFuture(
                        when (engine) {
                            "WARP" -> DesktopEngineStartOutcome.Failed(true, "offline")
                            "URNETWORK" -> DesktopEngineStartOutcome.Started
                            else -> error("Unconfigured engine $engine")
                        },
                    )
                },
            ).get(5, TimeUnit.SECONDS)
            assertEquals(if (ready) listOf("WARP", "URNETWORK") else listOf("URNETWORK"), attempts)
            assertEquals(DesktopAutoConnectCoordinator.Result.Connected("URNETWORK"), result)
        }
    }
}
