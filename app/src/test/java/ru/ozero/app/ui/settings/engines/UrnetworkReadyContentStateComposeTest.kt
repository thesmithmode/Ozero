package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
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
@Config(sdk = [34], application = Application::class, qualifiers = "w600dp-h1600dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UrnetworkReadyContentStateComposeTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun defaultsAndExplicitListStateFollowRecomposition() {
        val phase = mutableIntStateOf(0)
        val first = LazyListState()
        val second = LazyListState()
        rule.setContent {
            OzeroTheme {
                val balance = UrnetworkBalanceCardState(title = "Balance")
                val settings = UrnetworkSettingsState(
                    provide = null, trafficTitle = "Traffic", trafficValue = "0 B",
                    modeLabels = UrnetworkModeLabels(
                        "Mode", listOf("auto" to "Auto"), "Choose mode", "Fixed IP", "Anonymous",
                    ),
                    selectedMode = "auto", fixedIp = false, allowDirect = false, checkIpLabel = "Check IP",
                )
                val actions = UrnetworkSettingsActions(
                    selectMode = {}, toggleFixedIp = {}, toggleAllowDirect = {}, checkIp = {},
                )
                val header = UrnetworkLocationHeaderState(
                    title = "Locations", searchHint = "Search locations", query = "",
                    bestAvailable = "Best available", bestSelected = true,
                    searchTestTag = if (phase.intValue == 1) "search" else null,
                )
                val rows = (0..45).map {
                    UrnetworkLocationRowState("city-$it", "City $it", "", 1, false)
                }
                val groups = listOf(UrnetworkLocationGroupState(null, rows))
                if (phase.intValue == 0) {
                    UrnetworkReadyContent(balance, settings, actions, header, groups, {}, {}, {})
                } else {
                    UrnetworkReadyContent(
                        balance, settings, actions, header, groups, {}, {}, {},
                        modifier = Modifier.testTag("locations"),
                        listState = if (phase.intValue == 1) first else second,
                        banner = "Notice" to "Balance low",
                    )
                }
            }
        }
        rule.onNodeWithText("Balance").assertExists()
        rule.onNodeWithText("Notice").assertDoesNotExist()
        rule.onNodeWithText("Search locations").assertExists()
        rule.runOnIdle { phase.intValue = 1 }
        rule.onNodeWithText("Notice").assertExists()
        rule.onNodeWithTag("search").assertExists()
        rule.onNodeWithTag("locations").performScrollToIndex(10)
        rule.runOnIdle {
            assertTrue(first.firstVisibleItemIndex > 0)
            assertEquals(0, second.firstVisibleItemIndex)
            phase.intValue = 2
        }
        rule.onNodeWithText("Balance").assertExists()
        rule.onNodeWithTag("search").assertDoesNotExist()
        rule.onNodeWithText("Search locations").assertExists()
        rule.runOnIdle {
            assertTrue(first.firstVisibleItemIndex > 0)
            assertEquals(0, second.firstVisibleItemIndex)
        }
    }
}
