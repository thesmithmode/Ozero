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
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.shared.routing.RoutingComparisonFixture
import ru.ozero.shared.routing.routingComparisonConfig
import ru.ozero.shared.routingui.DnsProvider

@OptIn(ExperimentalTestApi::class)
class RoutingComparisonScreenshotTest {
    @Test
    fun `shared controls at 360 dp`() = runComposeUiTest {
        val initial = routingComparisonConfig()
        val config = mutableStateOf(initial)
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(360.dp, 700.dp).testTag("comparison_viewport")) {
                    RoutingComparisonFixture(config.value) { config.value = it }
                }
            }
        }
        val viewport = onNodeWithTag("comparison_viewport").assertIsDisplayed()
        val size = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, size.right - size.left)
        val image = viewport.captureToImage()
        val pixels = IntArray(image.width * image.height)
        image.readPixels(pixels)
        assertTrue(pixels.any { it != pixels.first() }, "Blank routing controls")
        val output = BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_ARGB)
        output.setRGB(0, 0, image.width, image.height, pixels, 0, image.width)
        val directory = File("build/reports/ui-screens")
        directory.mkdirs()
        assertTrue(ImageIO.write(output, "png", directory.resolve("routing-controls-360.png")))
        onNodeWithTag("routing_dns_provider_engine").assertIsSelected()
        onNodeWithTag("routing_dns_provider_google").performScrollTo().performClick().assertIsSelected()
        assertEquals(initial.copy(dnsProvider = DnsProvider.GOOGLE), config.value)
        onNodeWithTag("comparison_group_group1").performScrollTo().assertIsDisplayed()
    }
}
