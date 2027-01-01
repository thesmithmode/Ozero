package ru.ozero.app.ui.components

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TrafficPeriodsScenarioTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun defaultScrollKeepsPeriodSelectionAndReportsEachChange() {
        val selected = mutableStateOf(30)
        val selections = mutableListOf<Int>()
        rule.setContent {
            OzeroTheme {
                TrafficPeriods(listOf(30, 60), selected.value, { "$it seconds" }, {
                    selections += it
                    selected.value = it
                })
            }
        }
        rule.onNodeWithText("30 seconds").assertIsSelected()
        rule.onNodeWithText("60 seconds").performClick().assertIsSelected()
        rule.onNodeWithText("30 seconds").performClick().assertIsSelected()
        rule.runOnIdle { assertEquals(listOf(60, 30), selections) }
    }
}
