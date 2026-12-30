package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.settings.DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopVpnController.State

@OptIn(ExperimentalTestApi::class)
internal class MainHomeCleanupContentTest : MainAppContentFixture() {
    @Test
    @EnabledOnOs(OS.LINUX)
    fun `first Opera click waits for failed URnetwork owner and rejects a changed region`() {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val previous = AtomicReference(State.FAILED)
        val stops = AtomicInteger()
        val routes = AtomicInteger()
        try {
            content(configure = {
                assertTrue(policyRuntime.stopAndClose())
                physicalNetwork = { listOf("fixture-network") }
                userPreferences = userPreferences.copy(manualEngineId = "URNETWORK", urNetworkTermsAccepted = true)
                urNetworkSnapshot = urNetworkSnapshot.copy(
                    state = UrnetworkDesktopConnection.State.FAILED,
                    cleanupPending = true,
                )
                switchSessionsByOwner["URNETWORK"] = DesktopEngineSwitch.Session(
                    readState = previous::get,
                    cancelStart = { error("Failed owner is not starting") },
                    stop = {
                        stops.incrementAndGet()
                        entered.complete(Unit)
                        release.await()
                        previous.set(State.STOPPED)
                    },
                )
                takeoverRouteSnapshot = {
                    routes.incrementAndGet()
                    emptySet()
                }
            }) { state ->
                try {
                    click(onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}OPERA"))
                    assertEquals("OPERA", state.userPreferences.manualEngineId)
                    assertTrue(state.homeDismissedFailure)
                    runOnIdle { state.urNetworkSnapshot = state.urNetworkSnapshot.copy(cleanupPending = false) }
                    settle()
                    assertEquals(
                        DesktopPowerAction.START,
                        state.homeModel(DesktopHomeAccess.Standard, null).powerAction(),
                    )
                    click(onNodeWithContentDescription("Подключить VPN"))
                    awaitState { entered.isCompleted }
                    assertTrue(state.autoConnectPending)
                    assertEquals(State.FAILED, previous.get())
                    assertEquals(1, stops.get())
                    assertEquals(0, routes.get())
                    runOnIdle {
                        state.userPreferences = state.userPreferences.copy(
                            operaRegion = if (state.userPreferences.operaRegion == "AS") "EU" else "AS",
                        )
                    }
                    release.complete(Unit)
                    awaitState { !state.autoConnectPending && state.homeFailureCleanupComplete }
                    assertEquals(State.STOPPED, previous.get())
                    assertEquals(1, stops.get())
                    assertTrue(state.profileError?.contains(OPERA_ATTEMPT_CHANGED) == true)
                    assertEquals("OPERA", state.userPreferences.manualEngineId)
                    assertEquals(1, routes.get())
                    assertNull(state.policyRuntime.currentPolicySession)
                } finally {
                    release.complete(Unit)
                }
            }
        } finally {
            release.complete(Unit)
        }
    }

    @Test
    fun `cancel during cleanup takes precedence over the pending proxy start`() {
        content(configure = {
            proxyConnectionSnapshot = proxyConnectionSnapshot.copy(
                state = State.STARTING,
                operationPending = true,
                engineId = "singbox",
            )
        }) { state ->
            val generation = state.desktopIpMetadataRequestGeneration.get()
            var previous = State.VERIFIED
            val session = DesktopEngineSwitch.Session(
                readState = { previous },
                cancelStart = { error("The previous session already started") },
                stop = {
                    click(onNodeWithContentDescription("Отменить подключение"))
                    previous = State.STOPPED
                },
            )
            val result = runBlocking {
                state.engineSwitch.connect("SINGBOX", listOf(session)) { error("The switch was cancelled") }
            }
            assertEquals(DesktopEngineStartOutcome.Cancelled, result)
            assertEquals(State.STOPPED, previous)
            assertEquals(generation + 1, state.desktopIpMetadataRequestGeneration.get())
            assertNull(state.profileError)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["fptn", "byedpi"])
    fun `pending cleanup remains visible after the engine stops without exposing cancellation`(owner: String) {
        content { state ->
            runOnIdle {
                if (owner == "fptn") {
                    state.fptnSnapshot = state.fptnSnapshot.copy(operationPending = true)
                } else {
                    state.byeDpiOperationPending = true
                }
            }
            settle()
            onNodeWithContentDescription("Отменить подключение").assertDoesNotExist()
            onNodeWithContentDescription("Отключить VPN").assertIsNotEnabled()
            runOnIdle {
                state.fptnSnapshot = state.fptnConnection.snapshot()
                state.byeDpiOperationPending = false
            }
            settle()
            onNodeWithContentDescription("Отключить VPN").assertDoesNotExist()
            onNodeWithContentDescription("Подключить VPN").assertExists()
        }
    }

    @Test
    fun `disconnecting standalone ByeDPI waits for cleanup and releases the home button`() {
        content(configure = { byeDpiState = State.VERIFIED }) { state ->
            val generation = state.desktopIpMetadataRequestGeneration.get()
            click(onNodeWithContentDescription("Остановить ByeDPI"))
            awaitState { !state.byeDpiOperationPending && state.byeDpiState == State.STOPPED }
            settle()
            assertNull(state.activeEngineId)
            assertNull(state.byeDpiFailure)
            assertTrue(state.desktopIpMetadataRequestGeneration.get() > generation)
            onNodeWithContentDescription("Подключить VPN").assertExists()
        }
    }

    @Test
    fun `disconnecting a standalone FPTN snapshot refreshes ownership and releases metadata`() {
        content(configure = { fptnSnapshot = fptnSnapshot.copy(state = State.VERIFIED) }) { state ->
            val generation = state.desktopIpMetadataRequestGeneration.get()
            click(onNodeWithContentDescription("Отключить VPN"))
            assertEquals(State.STOPPED, state.fptnSnapshot.state)
            assertNull(state.activeEngineId)
            assertTrue(state.desktopIpMetadataRequestGeneration.get() > generation)
            onNodeWithContentDescription("Подключить VPN").assertExists()
        }
    }

    @Test
    fun `a proxy already disconnecting does not consume cancellation of a WARP registration`() {
        val registration = Job()
        try {
            content(configure = {
                warpRegistrationInProgress = true
                warpRegistrationJob = registration
                proxyConnectionSnapshot = proxyConnectionSnapshot.copy(
                    engineId = "opera",
                    operationPending = true,
                    disconnecting = true,
                    state = State.STOPPING,
                )
            }) { state ->
                click(onNodeWithContentDescription("Отменить подключение"))
                assertTrue(registration.isCancelled)
                assertNull(state.profileError)
            }
        } finally {
            registration.cancel()
        }
    }

    @Test
    fun `a direct sing-box disconnect releases metadata even before the monitor catches up`() {
        val lookup = Job()
        try {
            content(configure = {
                connectionSnapshot = connectionSnapshot.copy(state = State.VERIFIED)
                desktopIpMetadataLookup.set(DesktopIpMetadataLookup(lookup, "SINGBOX"))
            }) { state ->
                click(onNodeWithContentDescription("Отключить VPN"))
                assertTrue(lookup.isCancelled)
                assertNull(state.desktopIpMetadataLookup.get()?.job)
                assertNull(state.desktopIpMetadataLookup.get()?.engineId)
                assertNull(state.profileError)
            }
        } finally {
            lookup.cancel()
        }
    }
}
