package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.SwingUtilities
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.KaringHandover
import ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException

@EnabledOnOs(OS.LINUX)
internal class DesktopHandoverSelectionChangeTest : MainDesktopActionFixture() {
    private var conflictManager = "karing"
    private val starts = AtomicInteger()
    private val commands = CopyOnWriteArrayList<Boolean>()
    private val route = DesktopVpnRouteOwner("tun0", "karing", 7)

    override fun createWarpConnection() = DesktopWarpConnection(
        egressStartupOutcomeProvider = { _, _ ->
            starts.incrementAndGet()
            DesktopWarpConnection.StartupOutcome.Failed(
                LinuxHelperBrokerException(
                    "Conflict", errorCode = "ROUTE_CONFLICT", conflictInterface = route.interfaceName,
                    conflictOwner = route.displayName, handoverManager = conflictManager,
                ),
            )
        },
    )

    @ParameterizedTest
    @ValueSource(strings = ["manual-to-auto", "manual-to-manual", "auto-to-manual", "auto-priority"])
    fun `changed selection rejects a displayed handover prompt`(change: String) {
        val state = desktop
        val manual = change.startsWith("manual-")
        val priority = listOf("WARP", "FPTN")
        SwingUtilities.invokeAndWait {
            state.startConflict(manual, priority)
        }
        awaitUi { !autoConnectPending && handoverPrompt != null }
        val prompt = checkNotNull(state.handoverPrompt)
        SwingUtilities.invokeAndWait {
            assertTrue(prompt.canAutomaticallyHandover)
            assertEquals(if (manual) null else priority, prompt.remainingAutoPriority)
            assertEquals(1, starts.get())
            assertTrue(commands.isEmpty())
            state.userPreferences = when (change) {
                "manual-to-auto" -> state.userPreferences.copy(manualEngineId = null)
                "manual-to-manual", "auto-to-manual" -> state.userPreferences.copy(manualEngineId = "FPTN")
                else -> state.userPreferences.copy(engineAutoPriority = priority.reversed())
            }
        }
        assertEquals(DesktopEngineStartOutcome.Rejected, state.retryDesktopHandover(prompt).get(5, TimeUnit.SECONDS))
        assertTrue(commands.isEmpty())
        assertEquals(1, starts.get())
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `manual retry dialog keeps a stale prompt without starting or disconnecting`() {
        conflictManager = "manual"
        val state = desktop
        runComposeUiTest {
            mainClock.autoAdvance = false
            setContent { state.HandoverPromptDialog() }
            runOnIdle { state.startConflict(manual = true, priority = listOf("WARP", "FPTN")) }
            awaitState { !state.autoConnectPending && state.handoverPrompt != null }
            val prompt = checkNotNull(state.handoverPrompt)
            assertFalse(prompt.canAutomaticallyHandover)
            awaitMessage("Повторить")
            runOnIdle { state.userPreferences = state.userPreferences.copy(manualEngineId = "FPTN") }
            assertEquals(DesktopEngineStartOutcome.Rejected, state.retryDesktopManualHandover(prompt).join())
            click("Повторить")
            awaitState { !state.handoverRetryInProgress && state.handoverRetryError != null }
            assertSame(prompt, state.handoverPrompt)
            assertEquals("Не удалось запустить выбранный движок.", state.handoverRetryError)
            onNodeWithText("Повторить").assertIsEnabled()
            assertEquals(1, starts.get())
            assertTrue(commands.isEmpty())
        }
    }

    private fun DesktopAppState.startConflict(manual: Boolean, priority: List<String>) {
        val slot = localWarpSlot("Fixture")
        warpProfiles = listOf(slot)
        preferredWarpProfileId = slot.id
        warpRuntimeSupport = windowsWarpSupport(serviceAvailable = true)
        userPreferences = userPreferences.copy(
            manualEngineId = "WARP".takeIf { manual }, engineAutoPriority = priority,
        )
        takeoverRouteSnapshot = { setOf(route) }
        karingHandover = KaringHandover(
            linuxPreflight = { route }, snapshot = { setOf(route) },
            send = {
                commands += it
                true
            }, windows = { false }, pause = {},
        )
        autoConnectDesktopEngine()
    }
}
