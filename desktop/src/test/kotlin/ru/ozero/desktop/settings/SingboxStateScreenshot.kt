package ru.ozero.desktop.settings

import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.onChild
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue

@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.assertSingboxViewport() {
    val root = onRoot().getUnclippedBoundsInRoot()
    assertEquals(360.dp, root.right - root.left)
    assertEquals(720.dp, root.bottom - root.top)
    assertEquals(1f, density.density)
    assertEquals(1f, density.fontScale)
}

/** Saves the complete popup or dialog root at its native size. */
@OptIn(ExperimentalTestApi::class)
internal fun saveSingboxStateScreenshot(node: SemanticsNodeInteraction, name: String) {
    node.assertIsDisplayed()
    val semantics = node.fetchSemanticsNode()
    if (name == "import-menu") reportImportMenuBounds(semantics)
    val rootBounds = semantics.boundsInWindow
    val content = node.onChild().assertIsDisplayed()
    val bounds = content.fetchSemanticsNode().boundsInWindow
    assertTrue(
        bounds.width > 0 &&
            bounds.height > 0 &&
            bounds.height < rootBounds.height &&
            bounds.left >= rootBounds.left &&
            bounds.top >= rootBounds.top &&
            bounds.right <= rootBounds.right &&
            bounds.bottom <= rootBounds.bottom,
    )
    if (isDialog().matches(semantics)) {
        assertEquals(360f, rootBounds.width, "Viewport width: $name")
        assertEquals(360f, bounds.width, "Dialog width: $name")
    } else {
        assertTrue(isPopup().matches(semantics), "Expected popup: $name")
        assertTrue(bounds.width < rootBounds.width, "Popup width: $name")
    }
    val image = content.captureToImage()
    assertEquals(bounds.right.toInt() - bounds.left.toInt(), image.width, "Screenshot width: $name")
    assertEquals(bounds.bottom.toInt() - bounds.top.toInt(), image.height, "Screenshot height: $name")
    check(image.width > 0 && image.height > 0)
    val pixels = IntArray(image.width * image.height)
    image.readPixels(pixels)
    assertTrue(pixels.any { it != pixels.first() }, "Blank screenshot: $name")
    val output = BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_ARGB)
    output.setRGB(0, 0, image.width, image.height, pixels, 0, image.width)
    val directory = File("build/reports/ui-screens/singbox-windows").apply { mkdirs() }
    assertTrue(ImageIO.write(output, "png", directory.resolve("$name-${image.width}x${image.height}.png")))
}

private fun reportImportMenuBounds(root: SemanticsNode) {
    fun descendants(node: SemanticsNode): Sequence<SemanticsNode> =
        sequenceOf(node) + node.children.asSequence().flatMap { descendants(it) }
    val widest = descendants(root)
        .filter { it.config.contains(SemanticsProperties.Text) }
        .maxByOrNull { it.boundsInRoot.width }
    System.err.println(
        "import-menu geometry: root=${root.boundsInRoot}, children=" +
            "${root.children.map { it.boundsInRoot }}, widest-text-node=${widest?.boundsInRoot}",
    )
}
