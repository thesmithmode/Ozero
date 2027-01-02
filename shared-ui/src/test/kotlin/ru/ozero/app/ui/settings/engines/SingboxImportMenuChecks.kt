package ru.ozero.app.ui.settings.engines

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.SemanticsNodeInteractionsProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import kotlin.test.assertEquals
import kotlin.test.assertTrue

internal fun SemanticsNodeInteractionsProvider.openAndCheckSingboxImportMenu(): SemanticsNodeInteraction {
    val add = onNodeWithTag("singbox_add_button").assertIsDisplayed()
    println("import-menu anchor=${add.fetchSemanticsNode().boundsInWindow}")
    add.performClick()
    val popup = onNode(isPopup()).assertIsDisplayed()
    reportImportMenuBounds(popup.fetchSemanticsNode())
    for (label in listOf("Add subscription", "Add links manually", "Import from file")) {
        val item = onNodeWithText(label).assertIsDisplayed().getBoundsInRoot()
        assertEquals(147.dp, item.right - item.left, "$label menu width at 360 dp")
        val text = onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
        val bounds = text.getUnclippedBoundsInRoot()
        val layouts = mutableListOf<TextLayoutResult>()
        text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        assertEquals(label, layout.layoutInput.text.text)
        assertEquals(bounds, text.getBoundsInRoot(), "$label is clipped by an ancestor")
        val style = layout.layoutInput.style
        val width = layout.getLineRight(0) - layout.getLineLeft(0)
        println(
            "import-menu label=$label item=$item text=$bounds size=${layout.size} " +
                "intrinsicWidth=${layout.multiParagraph.maxIntrinsicWidth} lineWidth=$width " +
                "fontSize=${style.fontSize} fontWeight=${style.fontWeight} fontFamily=${style.fontFamily} " +
                "letterSpacing=${style.letterSpacing} lineHeight=${style.lineHeight}",
        )
        assertImportLabelFits(label, layout)
        assertTrue(bounds.left >= item.left && bounds.right <= item.right, label)
        assertTrue(bounds.top >= item.top && bounds.bottom <= item.bottom, label)
    }
    return popup
}

private fun assertImportLabelFits(label: String, layout: TextLayoutResult) {
    assertEquals(1, layout.lineCount, label)
    assertEquals(0, layout.getLineStart(0), label)
    assertEquals(label.length, layout.getLineEnd(0, visibleEnd = true), label)
    assertTrue(!layout.didOverflowHeight && !layout.isLineEllipsized(0), label)
    // Compose can rebuild the semantics paragraph at the menu's maximum width.
    // Check the actual line and glyphs against the measured text node.
    val left = layout.getLineLeft(0)
    val right = layout.getLineRight(0)
    assertTrue(left >= 0f && right <= layout.size.width, "$label line=$left..$right size=${layout.size}")
    val glyphs = label.indices.map { layout.getBoundingBox(it) }
    println("import-menu label=$label glyphWidths=${glyphs.map { it.width }}")
    glyphs.forEachIndexed { offset, glyph ->
        assertTrue(
            glyph.left >= 0f &&
                glyph.right <= layout.size.width &&
                glyph.top >= 0f &&
                glyph.bottom <= layout.size.height,
            "$label[$offset] bounds=$glyph size=${layout.size}",
        )
    }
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
