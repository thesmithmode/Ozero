package ru.ozero.app.ui.settings.engines

import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.LayoutDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

internal fun ComposeContentTestRule.namedRadioRow(
    tag: String,
    expectedText: String,
    expectedRole: Role? = Role.RadioButton,
    activateNative: Boolean = false,
): SemanticsNodeInteraction {
    val row = onNodeWithTag(tag).performScrollTo()
    val node = row.fetchSemanticsNode()
    val labels = node.config[SemanticsProperties.Text].map { it.text }
    assertEquals(listOf(expectedText), labels)
    assertEquals(expectedRole, node.config.getOrNull(SemanticsProperties.Role))
    onAllNodes(hasAnyAncestor(hasTestTag(tag)) and hasClickAction(), useUnmergedTree = true).assertCountEquals(0)
    runOnIdle {
        val provider = (checkNotNull(node.root) as ViewRootForTest).view.accessibilityNodeProvider!!
        val info = checkNotNull(provider.createAccessibilityNodeInfo(node.id))
        val nativeClass = if (expectedRole == null) "android.widget.TextView" else "android.widget.RadioButton"
        assertEquals(nativeClass, info.className.toString())
        assertTrue(info.isVisibleToUser && info.isFocusable && info.isCheckable)
        assertEquals(0, info.childCount)
        assertEquals(node.config[SemanticsProperties.Selected], info.isChecked)
        val canSelect = expectedRole == null || !info.isChecked
        assertEquals(canSelect, info.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK })
        assertEquals(expectedText, info.text?.toString())
        if (activateNative) assertTrue(provider.performAction(node.id, AccessibilityNodeInfo.ACTION_CLICK, null))
    }
    return row
}

internal fun SemanticsNodeInteraction.tapRadioIndicator(startPaddingDp: Int = 0): SemanticsNodeInteraction {
    val layout = fetchSemanticsNode().layoutInfo
    val offset = (startPaddingDp + 24) * layout.density.density
    return performTouchInput {
        click(Offset(if (layout.layoutDirection == LayoutDirection.Rtl) width - offset else offset, centerY))
    }
}
