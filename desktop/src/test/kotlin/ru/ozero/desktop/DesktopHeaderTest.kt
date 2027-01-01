package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertLeftPositionInRootIsEqualTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopColorMode

@OptIn(ExperimentalTestApi::class)
class DesktopHeaderTest {
    @OptIn(ExperimentalMaterial3Api::class)
    @Test
    fun `title starts at the Material small app bar position in both text directions`() = runComposeUiTest {
        val direction = mutableStateOf(LayoutDirection.Ltr)
        setContent {
            OzeroDesktopTheme {
                CompositionLocalProvider(LocalLayoutDirection provides direction.value) {
                    Column(Modifier.width(340.dp)) {
                        DesktopHeader("Desktop") {}
                        TopAppBar(
                            title = { Text("Material") },
                            navigationIcon = { IconButton(onClick = {}) {} },
                        )
                    }
                }
            }
        }
        for (value in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
            direction.value = value
            val actual = onNodeWithText("Desktop").fetchSemanticsNode().boundsInRoot
            val reference = onNodeWithText("Material").fetchSemanticsNode().boundsInRoot
            if (value == LayoutDirection.Ltr) {
                assertEquals(reference.left, actual.left)
            } else {
                assertEquals(reference.right, actual.right)
            }
        }
    }

    @Test
    fun `header follows the theme and keeps back accessible with a wrapped title`() = runComposeUiTest {
        val theme = mutableStateOf(DesktopColorMode.DARK)
        val scale = mutableStateOf(1f)
        var backs = 0
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, scale.value)) {
                OzeroDesktopTheme(theme.value) {
                    Box(Modifier.width(340.dp).testTag("header")) {
                        DesktopHeader("Разделение трафика") { backs++ }
                    }
                }
            }
        }
        val header = onNodeWithTag("header")
        val title = onNodeWithText("Разделение трафика")
        val back = onNodeWithContentDescription("Назад")
        for ((mode, color) in listOf(DesktopColorMode.DARK to 0xff0d1c3a, DesktopColorMode.LIGHT to 0xffffffff)) {
            theme.value = mode
            header.assertHeightIsEqualTo(64.dp)
            title.assertLeftPositionInRootIsEqualTo(56.dp)
            val pixel = IntArray(1)
            header.captureToImage().readPixels(pixel, width = 1, height = 1)
            assertEquals(color.toInt(), pixel.single())
            back.performClick()
        }
        scale.value = 1.6f
        val bounds = header.fetchSemanticsNode().boundsInRoot
        assertTrue(bounds.height > 64f)
        assertTrue(title.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.bottom <= bounds.bottom)
        back.assertIsDisplayed().performClick()
        runOnIdle { assertEquals(3, backs) }
    }
}
