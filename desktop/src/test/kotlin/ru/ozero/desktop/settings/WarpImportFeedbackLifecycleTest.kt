package ru.ozero.desktop.settings

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
internal class WarpImportFeedbackLifecycleTest : WarpProfileSettingsScreenTestFixture() {
    @Test
    fun openingANewScreenDoesNotReplayAnOldImport() = runComposeUiTest {
        val profile = slot("home", "Home WARP", ipv6 = false)
        render(State(listOf(profile), profile.id, stopped, importSuccessCount = 1), Calls())
        mainClock.autoAdvance = false
        advanceAnimation(650)
        onNodeWithTag("warp_import_success").assertDoesNotExist()
    }

    @Test
    fun reopeningAndClosingEditorDoesNotReplayAnAlreadySeenImport() = runComposeUiTest {
        val calls = Calls()
        val update = render(State(emptyList(), null, stopped), calls)
        mainClock.autoAdvance = false
        val profile = slot("home", "Home WARP", ipv6 = false)
        val imported = State(listOf(profile), profile.id, stopped, importSuccessCount = 1)
        onNodeWithTag("warp_import_button_empty").performClick()
        update(imported)
        advanceAnimation(650)
        onNodeWithTag("warp_import_success").assertIsDisplayed()
        advanceAnimation(1_600)
        onNodeWithTag("warp_import_success").assertDoesNotExist()
        warpProfileAction(profile.name, edit = true).performClick()
        advanceAnimation(80)
        onNodeWithTag("warp_edit_name").assertIsDisplayed()
        onNodeWithTag("warp_edit_back").performClick()
        advanceAnimation(650)
        onNodeWithTag("warp_import_success").assertDoesNotExist()
        assertEquals(listOf("import"), calls.events)
        onNodeWithTag("warp_import_button").performClick()
        update(imported.copy(importSuccessCount = 2))
        advanceAnimation(650)
        onNodeWithTag("warp_import_success").assertIsDisplayed()
        advanceAnimation(1_600)
        onNodeWithTag("warp_import_success").assertDoesNotExist()
        assertEquals(listOf("import", "import"), calls.events)
    }

    @Test
    fun importFinishingInAnOpenEditorIsShownOnceAfterReturning() = runComposeUiTest {
        val calls = Calls()
        val existing = slot("home", "Home WARP", ipv6 = false)
        val imported = slot("reserve", "Reserve WARP", ipv6 = false)
        val initial = State(listOf(existing), existing.id, stopped)
        val update = render(initial, calls)
        mainClock.autoAdvance = false
        onNodeWithTag("warp_import_button").performClick()
        warpProfileAction(existing.name, edit = true).performClick()
        advanceAnimation(80)
        onNodeWithTag("warp_edit_name").assertIsDisplayed()
        update(initial.copy(profiles = listOf(existing, imported), selected = imported.id, importSuccessCount = 1))
        advanceAnimation(2_300)
        onNodeWithTag("warp_import_success").assertDoesNotExist()
        onNodeWithTag("warp_edit_back").performClick()
        advanceAnimation(650)
        onNodeWithTag("warp_import_success").assertIsDisplayed()
        advanceAnimation(1_600)
        onNodeWithTag("warp_import_success").assertDoesNotExist()
        warpProfileAction(imported.name, edit = true).performClick()
        advanceAnimation(80)
        onNodeWithTag("warp_edit_back").performClick()
        advanceAnimation(650)
        onNodeWithTag("warp_import_success").assertDoesNotExist()
        assertEquals(listOf("import"), calls.events)
    }

    private fun ComposeUiTest.advanceAnimation(ms: Long) {
        val end = mainClock.currentTime + ms
        while (mainClock.currentTime < end) {
            mainClock.advanceTimeByFrame()
            waitForIdle()
        }
    }
}
