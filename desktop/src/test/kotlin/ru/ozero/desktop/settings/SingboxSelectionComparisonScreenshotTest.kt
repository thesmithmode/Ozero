package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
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
import ru.ozero.app.ui.settings.engines.SingboxSelectionComparisonFixture

@OptIn(ExperimentalTestApi::class)
class SingboxSelectionComparisonScreenshotTest {
    @Test
    fun sharedSelectionAt360Dp() = runComposeUiTest {
        val automatic = mutableStateOf(true)
        setContent {
            Box(Modifier.size(360.dp, 600.dp).testTag("singbox_comparison_viewport")) {
                SingboxSelectionComparisonFixture(automatic.value) { automatic.value = it }
            }
        }
        val viewport = onNodeWithTag("singbox_comparison_viewport").assertIsDisplayed()
        val bounds = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, bounds.right - bounds.left)
        val image = viewport.captureToImage()
        val pixels = IntArray(image.width * image.height)
        image.readPixels(pixels)
        assertTrue(pixels.any { it != pixels.first() })
        val output = BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_ARGB)
        output.setRGB(0, 0, image.width, image.height, pixels, 0, image.width)
        val directory = File("build/reports/ui-screens")
        directory.mkdirs()
        assertTrue(ImageIO.write(output, "png", directory.resolve("singbox-selection-360.png")))
        onNodeWithTag("comparison_auto").assertIsSelected()
        onNodeWithTag("comparison_profile").performClick().assertIsSelected()
        assertEquals(false, automatic.value)
        onNodeWithTag("comparison_sort").performClick().assertIsSelected()
        onNodeWithTag("comparison_subscription").performClick()
        onNodeWithTag("comparison_profile").assertDoesNotExist()
    }
}
