package ru.ozero.app.ui.settings.engines.singbox

import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import java.io.File
import org.junit.Assert.assertTrue

/** Saves the complete popup or dialog root at its native size. */
internal fun saveSingboxStateScreenshot(node: SemanticsNodeInteraction, name: String) {
    node.assertIsDisplayed()
    val source = node.captureToImage().asAndroidBitmap()
    check(source.width > 0 && source.height > 0)
    val pixels = IntArray(source.width * source.height)
    source.getPixels(pixels, 0, source.width, 0, 0, source.width, source.height)
    assertTrue("Blank screenshot: $name", pixels.any { it != pixels.first() })
    val directory = File("build/reports/ui-screens/singbox-windows").apply { mkdirs() }
    val file = directory.resolve("$name-${source.width}x${source.height}.png")
    file.outputStream().use {
        assertTrue(source.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
    }
}
