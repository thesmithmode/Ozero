package ru.ozero.desktop

import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopEngineOption

@OptIn(ExperimentalTestApi::class)
class DesktopHomeStartupTest {
    private val fixture = DesktopHomeScreenFixture()

    @Test
    fun `automatic startup never opens gfVPN catalogue without a user click`() = runComposeUiTest {
        mainClock.autoAdvance = false
        var starts = 0
        setContent {
            fixture.home(
                manualEngineId = DesktopEngineOption.GFVPN.name,
                selectedEngineAvailable = false,
                autoConnectAtLaunch = true,
                onAutoConnect = { starts++ },
            )
        }
        mainClock.advanceTimeBy(11_000)
        waitForIdle()
        onNodeWithTag("gfvpn-cyberportal-consent-confirm").assertDoesNotExist()
        assertEquals(0, starts)
    }

    @Test
    fun `auto connect ignores cancelled launch and uses latest callback on availability change`() = runComposeUiTest {
        mainClock.autoAdvance = false
        data class Launch(val requested: Boolean, val available: Boolean, val generation: Int)

        val state = mutableStateOf(Launch(requested = false, available = false, generation = 1))
        var rendered: Launch? = null
        val events = mutableListOf<String>()
        setContent {
            val current = state.value
            fixture.home(
                selectedEngineAvailable = current.available,
                autoConnectAtLaunch = current.requested,
                onAutoConnectHandled = { events += "handled" },
                onAutoConnectUnavailable = { events += "unavailable" },
                onConnect = { error("Launch must not use manual connect") },
                onAutoConnect = { events += "connect-${current.generation}" },
            )
            SideEffect { rendered = current }
        }

        fun render(next: Launch) {
            runOnIdle { state.value = next }
            waitUntil(timeoutMillis = 2_000) {
                mainClock.advanceTimeByFrame()
                runOnIdle { rendered == next }
            }
        }

        val pending = Launch(requested = true, available = false, generation = 1)
        render(pending)
        mainClock.advanceTimeBy(1_000)
        render(pending.copy(requested = false))
        mainClock.advanceTimeBy(10_500)
        waitForIdle()
        assertEquals(emptyList<String>(), events)

        render(pending)
        mainClock.advanceTimeBy(1_000)
        val ready = pending.copy(available = true, generation = 2)
        render(ready)
        mainClock.advanceTimeBy(500)
        waitForIdle()
        assertEquals(listOf("handled", "connect-2"), events)

        render(ready.copy(available = false))
        mainClock.advanceTimeBy(500)
        render(ready)
        mainClock.advanceTimeBy(10_500)
        waitForIdle()
        assertEquals(listOf("handled", "connect-2"), events)
    }

    @Test
    fun `auto connect starts when engine is available`() = runComposeUiTest {
        var handledCount = 0
        var connectCount = 0
        var unavailableCount = 0
        setContent {
            fixture.home(
                selectedEngineAvailable = true,
                autoConnectAtLaunch = true,
                onAutoConnectHandled = { handledCount++ },
                onAutoConnectUnavailable = { unavailableCount++ },
                onConnect = { error("Launch must not use manual connect") },
                onAutoConnect = { connectCount++ },
            )
        }
        waitForIdle()

        assertEquals(1, handledCount)
        assertEquals(1, connectCount)
        assertEquals(0, unavailableCount)
    }

    @Test
    fun `auto connect reports unavailable after waiting for an engine`() = runComposeUiTest {
        mainClock.autoAdvance = false
        var handledCount = 0
        var connectCount = 0
        var unavailableCount = 0
        setContent {
            fixture.home(
                selectedEngineAvailable = false,
                autoConnectAtLaunch = true,
                onAutoConnectHandled = { handledCount++ },
                onAutoConnectUnavailable = { unavailableCount++ },
                onConnect = { error("Launch must not use manual connect") },
                onAutoConnect = { connectCount++ },
            )
        }

        mainClock.advanceTimeBy(10_001)
        waitForIdle()

        assertEquals(1, handledCount)
        assertEquals(0, connectCount)
        assertEquals(1, unavailableCount)
    }
}
