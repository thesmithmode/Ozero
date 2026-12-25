package ru.ozero.desktop.settings

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.EngineSettingsComparisonFixture

@OptIn(ExperimentalTestApi::class)
class EngineSettingsSharedScreenshotTest {
    @Test
    fun sharedEngineSettingsAt360Dp() = runComposeUiTest {
        val gf = mutableStateOf("auto")
        val ur = mutableStateOf("auto")
        val fixed = mutableStateOf(false)
        val direct = mutableStateOf(false)
        val region = mutableStateOf(false)
        setContent { EngineSettingsComparisonFixture(gf, ur, fixed, direct, region) }
        val viewport = onNodeWithTag("engine_settings_360").assertIsDisplayed()
        assertEquals(360.dp, viewport.getUnclippedBoundsInRoot().right - viewport.getUnclippedBoundsInRoot().left)
        val image = viewport.captureToImage()
        val pixels = IntArray(image.width * image.height)
        image.readPixels(pixels)
        assertTrue(pixels.any { it != pixels.first() }, "Blank shared engine settings")
        val output = BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_ARGB)
        output.setRGB(0, 0, image.width, image.height, pixels, 0, image.width)
        val dir = File("build/reports/ui-screens").apply { mkdirs() }
        assertTrue(ImageIO.write(output, "png", dir.resolve("engine-settings-shared-360.png")))

        onNodeWithTag("gf-mode-whitelist-ru").performClick().assertIsSelected()
        onNodeWithTag("ur-mode-quality").performClick().assertIsSelected()
        onNodeWithTag("urnetwork_toggle_fixed_ip").performClick().assertIsOn()
        onNodeWithTag("ur-region").performClick().assertIsSelected()
    }
}
