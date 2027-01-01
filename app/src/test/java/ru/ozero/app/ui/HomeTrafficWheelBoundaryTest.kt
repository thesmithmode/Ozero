package ru.ozero.app.ui

import android.app.Application
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.components.HomeTrafficCard
import ru.ozero.app.ui.components.HomeTrafficModel
import ru.ozero.app.ui.components.TrafficTimeframe
import ru.ozero.app.ui.theme.OzeroTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w800dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HomeTrafficWheelBoundaryTest {
    @get:Rule val rule = createComposeRule()

    @Test
    @OptIn(ExperimentalTestApi::class)
    fun wheelMovesPageOnlyAfterPeriodsReachTheirBoundary() {
        val page = ScrollState(0)
        val model = HomeTrafficModel(
            samples = emptyList(), sessionStartMs = 0L,
            rxBps = 12.0, txBps = 34.0, rxBytes = 56L, txBytes = 78L,
            totalsAvailable = true, speedAvailable = true,
            labels = TrafficTimeframe.entries.associateWith { "Time period ${it.name}" },
            formatSpeed = { "speed-$it" }, formatTotal = { "total-$it" },
            formatUptime = { "uptime-$it" },
            cardTag = "traffic-card", chartTag = "traffic-chart", periodsTag = "traffic-periods",
            wheelScroll = true,
        )
        rule.setContent {
            OzeroTheme {
                Column(Modifier.width(240.dp).height(400.dp).verticalScroll(page)) {
                    HomeTrafficCard(model, compact = true)
                    Spacer(Modifier.height(600.dp))
                }
            }
        }
        val periods = rule.onNodeWithTag("traffic-periods")
        val last = rule.onNodeWithText("Time period H1")
        last.assertIsNotDisplayed()
        periods.performMouseInput {
            enter(center)
            scroll(20f)
        }
        last.assertIsDisplayed()
        rule.runOnIdle { assertEquals(0, page.value) }
        periods.performMouseInput { scroll(1f) }
        rule.runOnIdle { assertTrue(page.value > 0) }
    }
}
