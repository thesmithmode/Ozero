package ru.ozero.desktop

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DESKTOP_ENGINE_CHIPS_ROW_TEST_TAG
import ru.ozero.desktop.settings.DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX
import ru.ozero.desktop.settings.DesktopStrings

@OptIn(ExperimentalTestApi::class)
internal class MainFirstConnectionNavigationTest : MainAppContentFixture() {
    @Test
    fun `short first run reaches manual setup and changes engines after a blocked connection`() {
        content(
            width = 320.dp,
            surfaceSize = IntSize(320, 420),
            configure = { onboarding = true },
            autoAdvance = true,
        ) { state ->
            val language = "onboarding_locale_ja"
            assertFalse(onNodeWithTag(language).assertExists().isDisplayed())
            reveal(language)
            press(language)
            onNodeWithTag(language).assertIsSelected()
            press("onboarding_skip")
            assertFalse(state.preferencesStore.onboardingPending())
            assertEquals("ja", state.preferencesStore.load().languageTag)

            val parameters = "bottom_dock_tab_servers"
            onNodeWithTag(parameters).assertIsDisplayed()
            selectEngine(state, "FPTN")
            assertNull(state.fptnToken)
            val failedStatus = onNodeWithText(DesktopStrings.get("main_status_failed", "ja"))
            failedStatus.assertDoesNotExist()
            reveal("power_disc")
            press("power_disc")
            assertEquals(DesktopStrings.get("desktop_start_token", "ja"), state.profileError)
            failedStatus.performScrollTo().assertIsDisplayed()
            assertNull(state.activeEngineId)
            assertFalse(state.autoConnectPending)
            press(parameters)
            assertEquals(SettingsDestination.Fptn, state.settingsDestination)
            reveal("fptn_token_save")
            returnToSelection(state, "fptn_back", "FPTN")

            selectEngine(state, "SINGBOX")
            assertNull(state.profileError)
            failedStatus.assertDoesNotExist()
            press(parameters)
            assertEquals(SettingsDestination.Singbox, state.settingsDestination)
            onNodeWithTag("singbox_title").assertIsDisplayed()
            returnToSelection(state, "singbox_back_button", "SINGBOX")
        }
    }

    private fun ComposeUiTest.returnToSelection(state: DesktopAppState, back: String, id: String) {
        assertEquals(DesktopTab.Settings, state.selectedTab)
        press(back)
        onNodeWithTag(back).assertDoesNotExist()
        onNodeWithTag("bottom_dock_tab_home").assertIsDisplayed().assertIsSelected()
        reveal(DESKTOP_ENGINE_CHIPS_ROW_TEST_TAG)
        assertHomeSelection(state, id)
    }

    private fun ComposeUiTest.selectEngine(state: DesktopAppState, id: String) {
        val tag = DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX + id
        reveal(DESKTOP_ENGINE_CHIPS_ROW_TEST_TAG)
        reveal(tag)
        press(tag)
        assertHomeSelection(state, id)
    }

    private fun ComposeUiTest.assertHomeSelection(state: DesktopAppState, id: String) {
        onNodeWithTag(DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX + id).assertIsDisplayed().assertIsSelected()
        assertEquals(DesktopTab.Home, state.selectedTab)
        assertNull(state.settingsDestination)
        assertEquals(id, state.userPreferences.manualEngineId)
        assertEquals(id, state.preferencesStore.load().manualEngineId)
    }

    private fun ComposeUiTest.reveal(tag: String) {
        onNodeWithTag(tag).performScrollTo()
        waitForIdle()
        onNodeWithTag(tag).assertIsDisplayed()
    }

    private fun ComposeUiTest.press(tag: String) {
        onNodeWithTag(tag).assertIsDisplayed().assertIsEnabled().performMouseInput { click() }
        waitForIdle()
    }
}
