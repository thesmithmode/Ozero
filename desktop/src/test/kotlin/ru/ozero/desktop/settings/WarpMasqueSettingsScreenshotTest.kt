package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.AppSettingsWarpTransports
import ru.ozero.desktop.DesktopAppTestFixture
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.saveComparisonScreenshot

@OptIn(ExperimentalTestApi::class)
class WarpMasqueSettingsScreenshotTest {
    @TempDir lateinit var home: Path

    @Test
    fun masqueSettingsAt360Dp() = capture(false)

    @Test
    fun warpAndMasqueProductionAt360Dp() = capture(true)

    private fun capture(russian: Boolean) {
        val previous = System.setProperty("user.home", home.toString())
        try {
            DesktopAppTestFixture(home).use { fixture ->
                val state = fixture.contentState()
                val height = if (russian) 640.dp else 720.dp
                runComposeUiTest {
                    setContent {
                        OzeroDesktopTheme(languageTag = if (russian) "ru" else "en") {
                            Box(Modifier.size(360.dp, height).testTag("warp_masque_settings_viewport")) {
                                state.AppSettingsWarpTransports(Modifier)
                            }
                        }
                    }
                    val viewport = onNodeWithTag("warp_masque_settings_viewport").assertIsDisplayed()
                    val bounds = viewport.getUnclippedBoundsInRoot()
                    assertEquals(360.dp, bounds.right - bounds.left)
                    assertEquals(height, bounds.bottom - bounds.top)
                    onNodeWithTag("warp_transport_awg").assertIsSelected()
                    onNodeWithTag("warp_transport_apply").assertIsNotEnabled()
                    if (russian) {
                        onNodeWithText("Конфиг не сгенерирован").assertIsDisplayed()
                        saveComparisonScreenshot(viewport, "warp-production-360.png")
                    }
                    onNodeWithTag("warp_transport_masque").performClick().assertIsSelected()
                    onNodeWithTag("warp_settings").assertDoesNotExist()
                    val status = if (russian) "Профиль не зарегистрирован" else "No registered profile"
                    onNodeWithText(status).assertIsDisplayed()
                    val pill = onNodeWithTag("warp_transport_awg").getUnclippedBoundsInRoot()
                    val apply = onNodeWithTag("warp_transport_apply").assertIsEnabled().getUnclippedBoundsInRoot()
                    assertTrue(apply.top >= pill.bottom && apply.top - pill.bottom <= 24.dp)
                    val file = if (russian) "masque-preview-production-360.png" else "warp-masque-settings-360.png"
                    saveComparisonScreenshot(viewport, file)
                    runOnIdle { assertEquals("WARP", state.userPreferences.warpTransportId) }
                    onNodeWithTag("warp_transport_awg").performClick().assertIsSelected()
                    onNodeWithTag("warp_transport_apply").assertIsNotEnabled()
                    onNodeWithTag("warp_settings").assertIsDisplayed()
                }
            }
        } finally {
            if (previous == null) System.clearProperty("user.home") else System.setProperty("user.home", previous)
        }
    }
}
