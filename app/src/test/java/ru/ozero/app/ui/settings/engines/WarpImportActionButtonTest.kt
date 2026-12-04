package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.ozero.app.ui.theme.OzeroPalette
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.enginewarp.WarpConfig
import ru.ozero.enginewarp.WarpConfigSlot
import ru.ozero.enginewarp.WarpSettingsUiState

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WarpImportActionButtonTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun importButtonUsesFilledPaletteAndRemainsClickableInBothScreenStates() {
        var clickCount = 0
        var state by mutableStateOf(WarpSettingsUiState())
        assertEquals(OzeroPalette.Bg2, warpImportActionContainerColor)
        assertEquals(OzeroPalette.StateConnected, warpImportActionContentColor)
        composeRule.setContent {
            OzeroTheme {
                WarpScreenContent(
                    state = state,
                    cooldownRemainingMs = 0,
                    onGenerate = {},
                    onCancelGenerate = {},
                    onImportFile = { clickCount++ },
                    onSetActive = {},
                    onStartEdit = {},
                    onDeleteSlot = {},
                    modifier = Modifier.testTag(SCREEN_CONTENT_TAG),
                )
            }
        }

        assertImportButton(EMPTY_SCREEN_IMPORT_BUTTON_TAG)
        composeRule.runOnIdle { assertEquals(1, clickCount) }
        composeRule.runOnIdle {
            state = WarpSettingsUiState(
                slots = listOf(
                    WarpConfigSlot(
                        id = "warp-test-slot",
                        name = "WARP",
                        config = TEST_CONFIG,
                        isActive = true,
                    ),
                ),
                activeSlotId = "warp-test-slot",
            ),
        }
        assertImportButton(CONFIGURED_SCREEN_IMPORT_BUTTON_TAG)
        composeRule.runOnIdle { assertEquals(2, clickCount) }
    }

    private fun assertImportButton(tag: String) {
        val button = composeRule.onNodeWithTag(tag)
        button.assertIsDisplayed().assertIsEnabled()
        button.performClick()
    }

    private companion object {
        const val SCREEN_CONTENT_TAG = "warp_screen_content_test"
        const val EMPTY_SCREEN_IMPORT_BUTTON_TAG = "warp_import_button_empty"
        const val CONFIGURED_SCREEN_IMPORT_BUTTON_TAG = "warp_import_button"
        val TEST_CONFIG = WarpConfig(
            privateKey = "private-test",
            peerPublicKey = "peer-test",
            peerEndpoint = "warp.example:2408",
            interfaceAddressV4 = "172.16.0.2/32",
            interfaceAddressV6 = "2606:4700:110:8a4c::2/128",
        )
    }
}
