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
    val style = layout.layoutInput.style
    val lineWidths = (0 until layout.lineCount).map { layout.getLineRight(it) - layout.getLineLeft(it) }
    val lines = (0 until layout.lineCount).map {
        "[$it: offsets=${layout.getLineStart(it)}..${layout.getLineEnd(it)}, " +
            "left=${layout.getLineLeft(it)}, right=${layout.getLineRight(it)}, " +
            "top=${layout.getLineTop(it)}, bottom=${layout.getLineBottom(it)}, " +
            "baseline=${layout.getLineBaseline(it)}]"
    }
    println(
        "servers-empty viewport=${bounds.left},${bounds.top},${bounds.right},${bounds.bottom} " +
            "text=${textBounds.left},${textBounds.top},${textBounds.right},${textBounds.bottom} " +
            "density=${density.density} fontScale=${density.fontScale} " +
            "lineCount=${layout.lineCount} lineWidths=$lineWidths",
    )
    println(
        "servers-empty layout: size=${layout.size} constraints=${layout.layoutInput.constraints} " +
            "intrinsicWidth=${layout.multiParagraph.minIntrinsicWidth}..${layout.multiParagraph.maxIntrinsicWidth} " +
            "fontSize=${style.fontSize} fontWeight=${style.fontWeight} fontStyle=${style.fontStyle} " +
            "fontFamily=${style.fontFamily} letterSpacing=${style.letterSpacing} lineHeight=${style.lineHeight} " +
            "lines=$lines",
    )
    val glyphBounds = layout.layoutInput.text.text.indices.map { offset ->
        val glyph = layout.getBoundingBox(offset)
        "$offset:${glyph.left}..${glyph.right}"
    }
    println("servers-empty glyph-bounds=$glyphBounds")
    assertEquals(360f, bounds.width)
    assertEquals(1f, density.density)
    assertEquals(1f, density.fontScale)
    assertEquals(1, layout.lineCount)
    assertFalse(layout.hasVisualOverflow)
    assertFalse(layout.isLineEllipsized(0))
}
