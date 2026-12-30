package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.unit.IntSize
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue

/** Save the tested viewport and reject blank captures. */
@OptIn(ExperimentalTestApi::class)
internal fun saveComparisonScreenshot(
    viewport: SemanticsNodeInteraction,
    fileName: String,
    expectedSize: IntSize? = null,
) {
    val image = viewport.captureToImage()
    if (expectedSize != null) {
        assertEquals(expectedSize.width, image.width, "Screenshot width: $fileName")
        assertEquals(expectedSize.height, image.height, "Screenshot height: $fileName")
    }
    val pixels = IntArray(image.width * image.height)
    image.readPixels(pixels)
    assertTrue(pixels.any { it != pixels.first() }, "Blank screenshot: $fileName")
    val output = BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_ARGB)
    output.setRGB(0, 0, image.width, image.height, pixels, 0, image.width)
    val directory = File("build/reports/ui-screens").apply { mkdirs() }
    assertTrue(ImageIO.write(output, "png", directory.resolve(fileName)))
}
