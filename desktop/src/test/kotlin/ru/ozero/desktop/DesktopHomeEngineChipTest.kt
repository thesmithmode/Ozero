package ru.ozero.desktop

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.DesktopHomeScreenFixture.GfVpnHomeFixture
import ru.ozero.desktop.DesktopHomeScreenFixture.UnconfiguredEngineFixture
import ru.ozero.desktop.settings.DESKTOP_ENGINE_CHIPS_ROW_TEST_TAG
import ru.ozero.desktop.settings.DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX
import ru.ozero.desktop.settings.DESKTOP_ENGINE_SCROLLBAR_TEST_TAG
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.vpn.core.DesktopVpnController

@OptIn(ExperimentalTestApi::class)
class DesktopHomeEngineChipTest {
    private val fixture = DesktopHomeScreenFixture()

    @Test
    fun `empty gfVPN power button starts the selected engine without catalogue interception`() = runComposeUiTest {
        var starts = 0
        setContent {
            fixture.home(
                manualEngineId = DesktopEngineOption.GFVPN.name,
                selectedEngineAvailable = false,
                onConnect = { starts++ },
            )
        }
        onNodeWithContentDescription("Подключить VPN").performClick()
        onNodeWithTag("gfvpn-cyberportal-consent-confirm").assertDoesNotExist()
        onNodeWithTag("home-gfvpn-catalog").assertDoesNotExist()
        assertEquals(1, starts)
    }

    @Test
    fun `configured gfVPN starts normally without reopening catalogue consent`() = runComposeUiTest {
        var starts = 0
        setContent {
            fixture.home(manualEngineId = DesktopEngineOption.GFVPN.name, onConnect = { starts++ })
        }
        onNodeWithContentDescription("Подключить VPN").performClick()
        onNodeWithTag("gfvpn-cyberportal-consent-confirm").assertDoesNotExist()
        assertEquals(1, starts)
    }

    @Test
    fun `expert engine chips select available engines`() = runComposeUiTest {
        val selected = mutableStateOf<String?>("WARP")
        setContent {
            fixture.home(
                manualEngineId = selected.value,
                engineAutoPriority = listOf("BYEDPI", "WARP", "SINGBOX", "URNETWORK"),
                onManualEngineSelect = { selected.value = it },
            )
        }

        onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}BYEDPI").performScrollTo()
        onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}BYEDPI")
            .assertIsDisplayed()
            .assertIsEnabled()
            .performClick()
        assertEquals("BYEDPI", selected.value)
        onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}URNETWORK")
            .performScrollTo()
            .assertIsEnabled()
            .performClick()
        assertEquals("URNETWORK", selected.value)
        onNodeWithText("Авто").performClick()

        assertEquals(null, selected.value)
    }

    @Test
    fun `removed Telegram WSS has no home shortcut`() = runComposeUiTest {
        val selected = mutableStateOf<String?>("WARP")
        val explanations = mutableListOf<String>()
        setContent {
            fixture.home(
                manualEngineId = selected.value,
                onManualEngineSelect = { selected.value = it },
                onUnavailableEngine = { explanations += it },
            )
        }

        onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}TGWSS").assertDoesNotExist()
        assertEquals("WARP", selected.value)
        assertTrue(explanations.isEmpty())
    }

    @Test
    fun `manual chips outside Auto stay enabled and selection never opens settings`() =
        runComposeUiTest {
            val events = mutableListOf<String>()
            setContent {
                fixture.home(
                    manualEngineId = "WARP",
                    engineAutoPriority = listOf("WARP"),
                    onManualEngineSelect = { events += "select:$it" },
                )
            }

            for (id in listOf("OPERA", "URNETWORK", "FPTN", "SINGBOX")) {
                onNodeWithTag("$DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX$id")
                    .performScrollTo()
                    .assertIsEnabled()
                    .performClick()
            }

            assertEquals(
                listOf(
                    "select:OPERA",
                    "select:URNETWORK",
                    "select:FPTN",
                    "select:SINGBOX",
                ),
                events,
            )
        }

    @Test
    fun `selecting a chip does not switch or disconnect the active session`() = runComposeUiTest {
        val selected = mutableStateOf<String?>("SINGBOX")
        val actions = mutableListOf<String>()
        setContent {
            fixture.home(
                state = DesktopVpnController.State.ACTIVE_UNVERIFIED,

                manualEngineId = selected.value,
                selectedEngineAvailable = selected.value == "SINGBOX",
                onManualEngineSelect = { selected.value = it },
                onConnect = { actions += "connect" },
                onDisconnect = { actions += "disconnect" },
            )
        }

        onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}OPERA").performScrollTo().performClick()

        onNodeWithContentDescription("Отключить VPN").assertIsEnabled()
        assertEquals("OPERA", selected.value)
        assertEquals(emptyList<String>(), actions)
        onNodeWithText("Открыть настройки движка").assertDoesNotExist()
        onNodeWithText("Параметры движка").assertDoesNotExist()
    }

    @Test
    fun `unconfigured engine selection does not disconnect or open settings`() = runComposeUiTest {
        val selected = mutableStateOf<String?>("SINGBOX")
        val events = mutableListOf<String>()
        setContent {
            fixture.home(
                state = DesktopVpnController.State.ACTIVE_UNVERIFIED,
                manualEngineId = selected.value,
                onManualEngineSelect = {
                    selected.value = it
                    events += "select:$it"
                },
                onUnavailableEngine = { events += "settings:$it" },
                onConnect = { events += "connect" },
                onDisconnect = { events += "disconnect" },
            )
        }

        onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}GFVPN").performScrollTo().performClick()

        onNodeWithContentDescription("Отключить VPN").assertIsEnabled()
        assertEquals("GFVPN", selected.value)
        assertEquals(listOf("select:GFVPN"), events)
    }

    @Test
    fun `an unsupported gfVPN chip opens its explanation without replacing a working selection`() = runComposeUiTest {
        val events = mutableListOf<String>()
        setContent {
            fixture.home(
                state = DesktopVpnController.State.VERIFIED, manualEngineId = "SINGBOX",
                gfVpn = GfVpnHomeFixture(supported = false),
                onManualEngineSelect = { events += "select:$it" }, onUnavailableEngine = { events += "settings:$it" },
                onConnect = { events += "connect" }, onDisconnect = { events += "disconnect" },
            )
        }
        onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}GFVPN").performScrollTo().performClick()
        assertEquals(listOf("settings:GFVPN"), events)
        onNodeWithContentDescription("Отключить VPN").assertIsEnabled()
    }

    @Test
    fun `a failed manual selection does not open setup`() = runComposeUiTest {
        val requestedSelections = mutableListOf<String?>()
        fixture.unconfiguredEngineFixture = UnconfiguredEngineFixture(selectionAccepted = false)
        setContent {
            fixture.home(
                onManualEngineSelect = { requestedSelections += it },
            )
        }

        onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}OPERA").performScrollTo().performClick()

        assertEquals(listOf("OPERA"), requestedSelections)
    }

    @Test
    fun `ordinary wheel reaches the last engine in a 460 dp window`() = runComposeUiTest {
        val engineIds = DesktopEngineOption.entries.map { it.name }
        setContent {
            fixture.home(engineAutoPriority = engineIds)
        }

        val row = onNodeWithTag(DESKTOP_ENGINE_CHIPS_ROW_TEST_TAG).fetchSemanticsNode().boundsInRoot
        val firstChip = onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}AUTO").fetchSemanticsNode().boundsInRoot
        assertEquals(0f, row.left, 0.1f)
        assertEquals(row.width * 16f / 460f, firstChip.left, 1f)
        onNodeWithTag(DESKTOP_ENGINE_SCROLLBAR_TEST_TAG).assertIsDisplayed()
        onNodeWithTag(DESKTOP_ENGINE_CHIPS_ROW_TEST_TAG).performMouseInput {
            moveTo(center)
            repeat(20) { scroll(1f) }
        }

        onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}GFVPN").assertIsDisplayed()
    }

    @Test
    fun `dragging the horizontal thumb reaches the last engine`() = runComposeUiTest {
        val engineIds = DesktopEngineOption.entries.map { it.name }
        setContent {
            fixture.home(engineAutoPriority = engineIds)
        }

        onNodeWithTag(DESKTOP_ENGINE_SCROLLBAR_TEST_TAG).performMouseInput {
            moveTo(centerLeft.copy(x = 2f))
            press()
            moveTo(center)
            moveTo(centerRight)
            release()
        }

        onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}GFVPN").assertIsDisplayed()
    }

    @Test
    fun `expert home selects unavailable gfVPN without interrupting the active session`() =
        runComposeUiTest {
            val selected = mutableStateOf<String?>("WARP")
            setContent {
                fixture.home(
                    state = DesktopVpnController.State.ACTIVE_UNVERIFIED,

                    manualEngineId = selected.value,
                    engineAutoPriority = listOf("WARP", "SINGBOX"),
                    onManualEngineSelect = { selected.value = it },
                )
            }

            onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}GFVPN").performScrollTo()
            onNodeWithTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}GFVPN")
                .assertIsDisplayed()
                .assertIsEnabled()
                .performClick()
            assertEquals("GFVPN", selected.value)
            onNodeWithContentDescription("Отключить VPN").assertIsEnabled()
            // As on Android, home shows no explanatory paragraphs; the reason lives in the engine settings page.
            onAllNodesWithText("gfVPN сейчас доступен только на Android", substring = true).assertCountEquals(0)
            onAllNodesWithText("Импортировать JSON-профиль").assertCountEquals(0)
            onAllNodesWithText("Настроить WARP").assertCountEquals(0)
        }
}
