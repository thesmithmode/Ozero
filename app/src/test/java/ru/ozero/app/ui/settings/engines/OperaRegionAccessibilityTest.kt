package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w400dp-h900dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OperaRegionAccessibilityTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun regionsStayReadableAndSelectableWhenTextIsEnlargedInANarrowWindow() {
        val narrow = mutableStateOf(true)
        val region = mutableStateOf("EU")
        val labels = OperaLabels(
            "Summary", "Auto", "Region", "Selection", "Automatic", "Servers", "Checking", "Failed", "Retry", "Empty",
            listOf("EU" to "Европа", "AS" to "Азия", "AM" to "Америка"), emptyList(), null,
        )
        rule.setContent {
            val density = LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(density, if (narrow.value) 2f else 1f)) {
                Box(Modifier.width(if (narrow.value) 280.dp else 360.dp)) {
                    OperaSettingsScreen(
                        "Back", {}, labels, false, region.value, "", null, false, false, emptyList(),
                        {}, { region.value = it }, {}, {}, {},
                    )
                }
            }
        }
        fun chip(label: String) = rule.onNode(hasText(label) and hasClickAction())
        val europe = chip("Европа")
        val americas = chip("Америка")
        labels.regions.forEach { (_, text) ->
            chip(text).performScrollTo().assertIsDisplayed().assertWidthIsAtLeast(48.dp)
        }
        assertEquals(europe.getUnclippedBoundsInRoot().top, americas.getUnclippedBoundsInRoot().top)
        americas.performClick().assertIsSelected()
        rule.runOnIdle { narrow.value = false }
        assertEquals(europe.getUnclippedBoundsInRoot().top, americas.getUnclippedBoundsInRoot().top)
        americas.assertIsSelected()
    }
}
