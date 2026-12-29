package ru.ozero.desktop.settings

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import org.junit.jupiter.api.Assertions.assertTrue

/** Saves the complete popup or dialog root at its native size. */
@OptIn(ExperimentalTestApi::class)
internal fun saveSingboxStateScreenshot(node: SemanticsNodeInteraction, name: String) {
    node.assertIsDisplayed()
    val image = node.captureToImage()
    check(image.width > 0 && image.height > 0)
    val pixels = IntArray(image.width * image.height)
    image.readPixels(pixels)
    assertTrue(pixels.any { it != pixels.first() }, "Blank screenshot: $name")
    val output = BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_ARGB)
    output.setRGB(0, 0, image.width, image.height, pixels, 0, image.width)
    val directory = File("build/reports/ui-screens/singbox-windows").apply { mkdirs() }
    assertTrue(ImageIO.write(output, "png", directory.resolve("$name-${image.width}x${image.height}.png")))
}
