package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopVpnController.State

@OptIn(ExperimentalTestApi::class)
internal class MainHomeCleanupContentTest : MainAppContentFixture() {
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
                desktopIpMetadataLookupJob.set(lookup)
                desktopIpMetadataLookupEngineId.set("SINGBOX")
            }) { state ->
                click(onNodeWithContentDescription("Отключить VPN"))
                assertTrue(lookup.isCancelled)
                assertNull(state.desktopIpMetadataLookupJob.get())
                assertNull(state.desktopIpMetadataLookupEngineId.get())
                assertNull(state.profileError)
            }
        } finally {
            lookup.cancel()
        }
    }
}
