package ru.ozero.app.ui.components

import android.app.Application
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h700dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HomeCardAndDockVariantsTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun ipCardUpdatesPeerAndSupportsDirectArguments() {
        val stage = mutableStateOf(0)
        rule.setContent {
            OzeroTheme {
                when (stage.value) {
                    0 -> HomeIpCard(HomeIpModel("IP", ExitNodeStatus.Loading, "Loading", "Refresh", "Unknown"))
                    1 -> HomeIpCard(
                        HomeIpModel(
                            "IP", ExitNodeStatus.TextValue("Online"), "Loading", "Refresh", "Unknown",
                            peer = HomePeerValue("Peers", "2", "peer-count"),
                        ),
                    )
                    2 -> HomeIpCard("IP", ExitNodeStatus.TextValue("Direct"), "Loading", "Refresh", "Unknown")
                    else -> HomeIpCard(
                        title = "IP", status = ExitNodeStatus.TextValue("Updated"), loadingText = "Loading",
                        refreshText = "Refresh", unknownText = "Unknown", modifier = Modifier.testTag("direct-ip"),
                        peerTitle = "Devices", peers = { Text("4 devices") },
                    )
                }
            }
        }
        rule.onNodeWithText("Loading").assertIsDisplayed()
        rule.onNodeWithText("Peers").assertDoesNotExist()
        rule.runOnIdle { stage.value = 1 }
        rule.onNodeWithText("Online").assertIsDisplayed()
        rule.onNodeWithText("Peers").assertIsDisplayed()
        rule.onNodeWithTag("peer-count").assertIsDisplayed()
        rule.onNodeWithText("2").assertIsDisplayed()
        rule.runOnIdle { stage.value = 2 }
        rule.onNodeWithTag("peer-count").assertDoesNotExist()
        rule.onNodeWithText("Direct").assertIsDisplayed()
        rule.runOnIdle { stage.value = 3 }
        rule.onNodeWithTag("direct-ip").assertIsDisplayed()
        rule.onNodeWithText("Updated").assertIsDisplayed()
        rule.onNodeWithText("Devices").assertIsDisplayed()
        rule.onNodeWithText("4 devices").assertIsDisplayed()
    }

    @Test
    fun proxyCopiesCurrentModelValueAfterReplacement() {
        val port = mutableStateOf("1080")
        val copied = mutableListOf<String>()
        rule.setContent {
            OzeroTheme {
                HomeProxyCard(
                    HomeProxyModel(
                        "Proxy", "SOCKS", "127.0.0.1", port.value, "Copy", "Local", "endpoint:${port.value}",
                    ),
                    onCopy = { copied += it },
                )
            }
        }
        rule.onNodeWithText("1080").assertIsDisplayed()
        rule.onNodeWithText("Copy").performClick()
        rule.runOnIdle { port.value = "8080" }
        rule.onNodeWithText("1080").assertDoesNotExist()
        rule.onNodeWithText("8080").assertIsDisplayed()
        rule.onNodeWithText("Copy").performClick()
        rule.runOnIdle { assertEquals(listOf("endpoint:1080", "endpoint:8080"), copied) }
    }

    @Test
    fun dockAcceptsDefaultAndExplicitOptionsWhenTabsChange() {
        val changed = mutableStateOf(false)
        val selected = mutableListOf<String>()
        rule.setContent {
            OzeroTheme {
                if (changed.value) {
                    BottomDock(
                        tabs = listOf(DockTab("new", Icons.Default.Home, "New")), activeTabId = "new",
                        onTabSelected = { selected += it }, modifier = Modifier.testTag("explicit-dock"),
                        adaptiveLabels = true, edge = Color.Red, inactive = Color.Blue,
                    )
                } else {
                    BottomDock(listOf(DockTab("old", Icons.Default.Home, "Old")), "old", { selected += it })
                }
            }
        }
        rule.onNodeWithTag("${BOTTOM_DOCK_TAB_TEST_TAG_PREFIX}old").assertIsSelected().performClick()
        rule.runOnIdle { changed.value = true }
        rule.onNodeWithTag("${BOTTOM_DOCK_TAB_TEST_TAG_PREFIX}old").assertDoesNotExist()
        rule.onNodeWithTag("explicit-dock").assertIsDisplayed()
        rule.onNodeWithTag("${BOTTOM_DOCK_TAB_TEST_TAG_PREFIX}new").assertIsSelected().performClick()
        rule.runOnIdle { assertEquals(listOf("old", "new"), selected) }
    }
}
