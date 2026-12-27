package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DESKTOP_TRAFFIC_STATS_LIST_TEST_TAG

@OptIn(ExperimentalTestApi::class)
internal class TrafficRouteComparisonScreenshotTest : MainAppContentFixture() {
    @Test
    fun emptyHistoryAt360Dp() {
        content(SettingsDestination.TrafficStats, width = 360.dp) {
            val viewport = onNodeWithTag("app_content_viewport").assertIsDisplayed()
            val bounds = viewport.getUnclippedBoundsInRoot()
            assertEquals(360.dp, bounds.right - bounds.left)
            onNodeWithTag(DESKTOP_TRAFFIC_STATS_LIST_TEST_TAG).assertIsDisplayed()
            saveComparisonScreenshot(viewport, "traffic-route-empty-360.png")
        }
    }
}
