package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.settings.engines.WarpMasqueChoice
import ru.ozero.app.ui.settings.engines.WarpMasqueTransportSelector
import ru.ozero.desktop.DesktopHeader
import ru.ozero.desktop.OzeroDesktopPalette
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.engines.masque.MasqueTransport
import ru.ozero.desktop.saveComparisonScreenshot

@OptIn(ExperimentalTestApi::class)
class WarpMasqueSettingsScreenshotTest {
    @Test
    fun masqueSettingsAt360Dp() = runComposeUiTest {
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                Surface(
                    modifier = Modifier.size(360.dp, 720.dp).testTag("warp_masque_settings_viewport"),
                    color = OzeroDesktopPalette.Bg0,
                ) {
                    Column(Modifier.fillMaxSize()) {
                        DesktopHeader("WARP", onBack = {})
                        WarpMasqueTransportSelector(
                            selected = WarpMasqueChoice.MASQUE,
                            warpLabel = "AmneziaWG",
                            masqueLabel = "MASQUE",
                            applyLabel = "Apply",
                            applyVisible = true,
                            applyEnabled = true,
                            onSelect = {},
                            onApply = {},
                        )
                        DesktopMasqueSettingsScreen(
                            registered = false,
                            transport = MasqueTransport.AUTO,
                            autoEnabled = true,
                            canClear = false,
                            active = false,
                            busy = false,
                            error = null,
                            onRegister = {},
                            onClear = {},
                            onTransport = {},
                            onAutoEnabled = {},
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
        val viewport = onNodeWithTag("warp_masque_settings_viewport").assertIsDisplayed()
        val bounds = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, bounds.right - bounds.left)
        assertEquals(720.dp, bounds.bottom - bounds.top)
        onNodeWithTag("warp_transport_masque").assertIsSelected()
        onNodeWithText("No registered profile").assertIsDisplayed()
        saveComparisonScreenshot(viewport, "warp-masque-settings-360.png")
    }
}
