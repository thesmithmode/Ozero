package ru.ozero.desktop.settings

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.EngineSettingsComparisonFixture
import ru.ozero.app.ui.UrnetworkBalanceComparisonFixture
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.saveComparisonScreenshot

@OptIn(ExperimentalTestApi::class)
class EngineSettingsSharedScreenshotTest {
    @Test
    fun sharedEngineSettingsAt360Dp() = runComposeUiTest {
        val gf = mutableStateOf("auto")
        val ur = mutableStateOf("auto")
        val fixed = mutableStateOf(false)
        val direct = mutableStateOf(false)
        val region = mutableStateOf(false)
        setContent { OzeroDesktopTheme { EngineSettingsComparisonFixture(gf, ur, fixed, direct, region) } }
        val viewport = onNodeWithTag("engine_settings_360").assertIsDisplayed()
        assertEquals(360.dp, viewport.getUnclippedBoundsInRoot().right - viewport.getUnclippedBoundsInRoot().left)
        saveComparisonScreenshot(viewport, "engine-settings-shared-360.png")

        onNodeWithTag("gf-mode-whitelist-ru").performClick().assertIsSelected()
        onNodeWithTag("ur-mode-quality").performClick().assertIsSelected()
        onNodeWithTag("urnetwork_toggle_fixed_ip").performClick().assertIsOn()
        onNodeWithTag("ur-region").performClick().assertIsSelected()
    }

    @Test
    fun sharedUrnetworkBalanceAt360Dp() = runComposeUiTest {
        setContent { OzeroDesktopTheme { UrnetworkBalanceComparisonFixture() } }
        val viewport = onNodeWithTag("urnetwork_balance_360").assertIsDisplayed()
        assertEquals(360.dp, viewport.getUnclippedBoundsInRoot().right - viewport.getUnclippedBoundsInRoot().left)
        saveComparisonScreenshot(viewport, "urnetwork-balance-shared-360.png")
    }
}
