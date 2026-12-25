package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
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
import ru.ozero.app.ui.settings.engines.WarpEmptyActions
import ru.ozero.app.ui.settings.engines.WarpEmptyCard
import ru.ozero.app.ui.settings.engines.WarpMasqueChoice
import ru.ozero.app.ui.settings.engines.WarpMasqueTransportSelector
import ru.ozero.desktop.OzeroDesktopTheme

@OptIn(ExperimentalTestApi::class)
class WarpSharedUiScreenshotTest {
    @Test
    fun sharedWarpMasqueControlsAt360Dp() = runComposeUiTest {
        val selected = mutableStateOf(WarpMasqueChoice.WARP)
        var generated = 0
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                Column(Modifier.size(360.dp, 300.dp).testTag("warp_shared_viewport")) {
                    WarpMasqueTransportSelector(
                        selected = selected.value,
                        warpLabel = "AmneziaWG",
                        masqueLabel = "MASQUE",
                        applyLabel = "Apply",
                        applyVisible = true,
                        applyEnabled = true,
                        onSelect = { selected.value = it },
                        onApply = {},
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    )
                    WarpEmptyCard("No profile", null) {
                        WarpEmptyActions("Generate", "Import", { generated++ }, {})
                    }
                }
            }
        }
        val viewport = onNodeWithTag("warp_shared_viewport").assertIsDisplayed()
        assertEquals(360.dp, viewport.getUnclippedBoundsInRoot().right - viewport.getUnclippedBoundsInRoot().left)
        val image = viewport.captureToImage()
        val pixels = IntArray(image.width * image.height)
        image.readPixels(pixels)
        assertTrue(pixels.any { it != pixels.first() }, "Blank shared WARP controls")
        val output = BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_ARGB)
        output.setRGB(0, 0, image.width, image.height, pixels, 0, image.width)
        val directory = File("build/reports/ui-screens")
        directory.mkdirs()
        assertTrue(ImageIO.write(output, "png", directory.resolve("warp-shared-controls-360.png")))

        onNodeWithTag("warp_transport_awg").assertIsSelected()
        onNodeWithTag("warp_transport_masque").performClick().assertIsSelected()
        onNodeWithTag("warp_transport_apply").assertIsDisplayed().assertIsEnabled()
        onNodeWithTag("warp_generate_button").performClick()
        assertEquals(1, generated)
    }
}
