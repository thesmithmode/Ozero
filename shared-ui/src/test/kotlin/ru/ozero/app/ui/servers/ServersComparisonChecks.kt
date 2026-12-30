package ru.ozero.app.ui.servers

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import kotlin.test.assertEquals
import kotlin.test.assertFalse

internal fun checkEmptyServersText(viewport: SemanticsNodeInteraction, text: SemanticsNodeInteraction) {
    val bounds = viewport.fetchSemanticsNode().boundsInRoot
    val textBounds = text.fetchSemanticsNode().boundsInRoot
    val layouts = mutableListOf<TextLayoutResult>()
    text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
    val layout = layouts.single()
    val density = layout.layoutInput.density
    val lineWidths = (0 until layout.lineCount).map { layout.getLineRight(it) - layout.getLineLeft(it) }
    println(
        "servers-empty viewport=${bounds.left},${bounds.top},${bounds.right},${bounds.bottom} " +
            "text=${textBounds.left},${textBounds.top},${textBounds.right},${textBounds.bottom} " +
            "density=${density.density} fontScale=${density.fontScale} " +
            "lineCount=${layout.lineCount} lineWidths=$lineWidths",
    )
    assertEquals(360f, bounds.width)
    assertEquals(1f, density.density)
    assertEquals(1f, density.fontScale)
    assertEquals(1, layout.lineCount)
    assertFalse(layout.hasVisualOverflow)
    assertFalse(layout.isLineEllipsized(0))
}
