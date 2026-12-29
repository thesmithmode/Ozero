package ru.ozero.desktop

import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

@OptIn(ExperimentalTestApi::class)
internal class DesktopViewportTest : OzeroDesktopAppNavigationTestFixture() {
    @ParameterizedTest
    @CsvSource("360,640", "720,405")
    fun `settings pages fit the viewport and return to the originating home screen`(width: Int, height: Int) {
        DesktopAppTestFixture(home).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                val viewport = Modifier.size(width.dp, height.dp).testTag("app-viewport")
                setContent { fixture.Content(viewport = viewport) }
                settle()
                capture("Home", width, height)
                for (tab in listOf(DesktopTab.Settings, DesktopTab.SplitTunnel, DesktopTab.Servers)) {
                    runOnIdle { fixture.navigationState.openTab(tab) }
                    settle()
                    capture(tab.name, width, height)
                    back()
                    assertEquals(DesktopTab.Home, fixture.navigationState.selectedTabState.value)
                    assertEquals(null, fixture.navigationState.settingsDestinationState.value)
                }
                for (destination in SettingsDestination.entries) {
                    runOnIdle { fixture.navigationState.openHomeDestination(destination) }
                    settle()
                    assertEquals(DesktopTab.Settings, fixture.navigationState.selectedTabState.value)
                    assertEquals(destination, fixture.navigationState.settingsDestinationState.value)
                    // Raw log content is never included in the visual report.
                    if (destination != SettingsDestination.Logs) capture(destination.name, width, height)
                    val revision = fixture.navigationState.revision
                    val backControl = when (destination) {
                        SettingsDestination.ByeDpi -> onNodeWithTag("byedpi_back")
                        SettingsDestination.Fptn -> onNodeWithTag("fptn_back")
                        SettingsDestination.Singbox -> onNodeWithTag("singbox_back_button")
                        SettingsDestination.Urnetwork -> onNodeWithTag("urnetwork_back")
                        else -> onNodeWithContentDescription("Назад")
                    }
                    try {
                        backControl.assertIsDisplayed().assertIsEnabled().performClick()
                    } catch (error: AssertionError) {
                        throw AssertionError("Back control: $destination at ${width}x$height", error)
                    }
                    settle()
                    assertEquals(revision + 1, fixture.navigationState.revision)
                    assertEquals(DesktopTab.Home, fixture.navigationState.selectedTabState.value)
                    assertEquals(null, fixture.navigationState.settingsDestinationState.value)
                }
            }
        }
    }

    private fun ComposeUiTest.capture(name: String, width: Int, height: Int) {
        val image = onNodeWithTag("app-viewport").assertIsDisplayed().captureToImage()
        assertTrue(image.width > 0 && image.height > 0)
        assertEquals(width.toDouble() / height, image.width.toDouble() / image.height, 0.003, name)
        val pixels = IntArray(image.width * image.height)
        image.readPixels(pixels)
        assertTrue(pixels.any { it != pixels.first() }, "Blank screen: $name")
        val output = BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_ARGB)
        output.setRGB(0, 0, image.width, image.height, pixels, 0, image.width)
        val directory = File("build/reports/ui-screens/${width}x$height")
        directory.mkdirs()
        assertTrue(ImageIO.write(output, "png", directory.resolve("$name.png")))
    }
}
