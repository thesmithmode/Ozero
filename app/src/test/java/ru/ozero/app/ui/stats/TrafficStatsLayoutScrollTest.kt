package ru.ozero.app.ui.stats

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w480dp-h850dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TrafficStatsLayoutScrollTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun listsMeasureSpacingAndChartAfterScrolling() {
        val explicit = mutableStateOf(false)
        val state = LazyListState()
        val data = StatsChartData(1, emptyMap(), 0f, 3, listOf("0"), emptyList(), emptyMap(), Color.Gray)
        composeRule.setContent {
            OzeroTheme {
                val content: androidx.compose.foundation.lazy.LazyListScope.() -> Unit = {
                    items(30) { index ->
                        if (index == 10) {
                            Box(Modifier.size(200.dp, 100.dp).testTag("chart_item")) {
                                StatsTrafficChart(data)
                            }
                        } else {
                            Text("Item $index", Modifier.height(40.dp).testTag("item_$index"))
                        }
                    }
                }
                if (explicit.value) {
                    TrafficStatsList(Modifier.height(240.dp).testTag("list"), state, content)
                } else {
                    Box(Modifier.height(240.dp)) { TrafficStatsList(content = content) }
                }
            }
        }
        fun verify() {
            val chart = composeRule.onNodeWithTag("chart_item").fetchSemanticsNode().boundsInRoot
            val next = composeRule.onNodeWithTag("item_11").fetchSemanticsNode().boundsInRoot
            val axis = composeRule.onNodeWithTag("traffic_chart_y_axis").fetchSemanticsNode().boundsInRoot
            val plot = composeRule.onNodeWithTag("traffic_chart_plot").fetchSemanticsNode().boundsInRoot
            assertEquals(12f, next.top - chart.bottom, 0.5f)
            assertEquals(44f, axis.width, 0.5f)
            assertEquals(4f, plot.left - axis.right, 0.5f)
            assertEquals(axis.bottom, plot.bottom, 0.5f)
            assertTrue(plot.width > 0f && plot.height > 0f)
            composeRule.onNodeWithTag("traffic_chart_x_axis").assertDoesNotExist()
        }
        composeRule.onNode(hasScrollToIndexAction()).performScrollToIndex(10)
        verify()
        composeRule.runOnIdle { explicit.value = true }
        composeRule.onNodeWithTag("list").performScrollToIndex(10)
        verify()
        composeRule.runOnIdle { assertEquals(10, state.firstVisibleItemIndex) }
    }

    @Test
    fun chartUsesMinimumHeightInsideVerticalScroll() {
        val data = StatsChartData(2, emptyMap(), 0f, 2, listOf("0"), listOf("start", "end"), emptyMap(), Color.Gray)
        composeRule.setContent {
            OzeroTheme {
                Column(Modifier.size(220.dp, 180.dp).verticalScroll(rememberScrollState())) {
                    StatsTrafficChart(data, Modifier.width(200.dp).heightIn(min = 120.dp))
                }
            }
        }
        val axis = composeRule.onNodeWithTag("traffic_chart_y_axis").fetchSemanticsNode().boundsInRoot
        val plot = composeRule.onNodeWithTag("traffic_chart_plot").fetchSemanticsNode().boundsInRoot
        val labels = composeRule.onNodeWithTag("traffic_chart_x_axis").fetchSemanticsNode().boundsInRoot
        assertTrue(plot.height > 0f)
        assertEquals(axis.bottom, plot.bottom, 0.5f)
        assertEquals(plot.bottom, labels.top, 0.5f)
        assertEquals(plot.left, labels.left, 0.5f)
    }
}
