package ru.ozero.desktop.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.UrnetworkLocationsComparisonFixture
import ru.ozero.app.ui.UrnetworkSettingsComparisonFixture
import ru.ozero.app.ui.settings.engines.UrnetworkProvideNetworkSection
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopLocationChoice
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopLocationItem
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopPerformanceSettings
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopServices
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopSharedTraffic
import ru.ozero.desktop.engines.urnetwork.UrnetworkServiceLoad
import ru.ozero.desktop.saveComparisonScreenshot

@OptIn(ExperimentalTestApi::class)
class UrnetworkSettingsScreen360Test {
    @Test
    fun `shared settings card matches Android at 360dp`() = runComposeUiTest {
        var clicks = 0
        setContent { OzeroDesktopTheme { UrnetworkSettingsComparisonFixture { clicks++ } } }
        val viewport = onNodeWithTag("urnetwork_card_viewport").assertIsDisplayed()
        assertEquals(360.dp, viewport.getUnclippedBoundsInRoot().right - viewport.getUnclippedBoundsInRoot().left)
        saveComparisonScreenshot(viewport, "urnetwork-card-shared-360.png")
        onNodeWithText("Shared traffic").performClick()
        assertEquals(1, clicks)
    }

    @Test
    fun `provide network choices have equal bounds when a label wraps`() = runComposeUiTest {
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                Column(Modifier.size(328.dp, 200.dp)) {
                    UrnetworkProvideNetworkSection(
                        title = "Share bandwidth", modeTitle = "Provide on network", description = null,
                        choices = listOf("wifi" to "Only on an unmetered network", "all" to "On any network"),
                        selected = "wifi", onSelect = {},
                    )
                }
            }
        }
        val layouts = mutableListOf<TextLayoutResult>()
        onNodeWithText("Only on an unmetered network", useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertTrue(layouts.single().lineCount > 1)
        val first = onNode(hasText("Only on an unmetered network") and hasClickAction())
            .getUnclippedBoundsInRoot()
        val second = onNode(hasText("On any network") and hasClickAction()).getUnclippedBoundsInRoot()
        assertEquals(first.top, second.top)
        assertEquals(first.bottom, second.bottom)
    }

    @Test
    fun `shared location rows retain selection at 360dp`() = runComposeUiTest {
        val selected = mutableStateOf("Germany")
        val names = mutableStateOf(listOf("Germany", "Japan"))
        setContent { OzeroDesktopTheme { UrnetworkLocationsComparisonFixture(selected, names.value) } }
        val viewport = onNodeWithTag("urnetwork_locations_viewport").assertIsDisplayed()
        assertEquals(360.dp, viewport.getUnclippedBoundsInRoot().right - viewport.getUnclippedBoundsInRoot().left)
        saveComparisonScreenshot(viewport, "urnetwork-locations-shared-360.png")
        onNodeWithTag("urnetwork_fixture_Japan").performClick().assertIsSelected()
        runOnIdle { names.value = names.value.reversed() }
        onNodeWithTag("urnetwork_fixture_Japan").assertIsSelected()
        assertEquals("Japan", selected.value)
    }

    @Test
    fun `unsupported state remains explicit at 360dp`() = runComposeUiTest {
        setContent {
            OzeroDesktopTheme {
                Box(
                    Modifier.size(360.dp, 720.dp)
                        .background(MaterialTheme.colorScheme.background)
                        .testTag("ur_unavailable_360"),
                ) {
                    UrnetworkDesktopSettingsScreen(
                        runtimeSupported = false,
                        connection = UrnetworkDesktopConnection.Snapshot(
                            UrnetworkDesktopConnection.State.STOPPED, null,
                        ),
                    )
                }
            }
        }
        val viewport = onNodeWithTag("ur_unavailable_360").assertIsDisplayed()
        saveComparisonScreenshot(viewport, "urnetwork-unavailable-unaccepted-360.png")
        onNodeWithText("Условия URnetwork").assertDoesNotExist()
    }

    @Test
    fun `offline and ready screens stay usable at 360dp`() = runComposeUiTest {
        var backs = 0
        var loading by mutableStateOf(true)
        var connected by mutableStateOf(false)
        var query by mutableStateOf("")
        var selection by mutableStateOf<UrnetworkDesktopLocationChoice?>(null)
        var performance by mutableStateOf(UrnetworkDesktopPerformanceSettings())
        val location = UrnetworkDesktopLocationChoice(
            "11111111-1111-4111-8111-111111111111", "Germany", "country", "DE",
        )
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                Box(
                    Modifier.size(360.dp, 720.dp)
                        .background(MaterialTheme.colorScheme.background)
                        .testTag("ur_screen_360"),
                ) {
                    UrnetworkDesktopSettingsScreen(
                        onBack = { backs++ },
                        runtimeSupported = true,
                        connection = UrnetworkDesktopConnection.Snapshot(
                            if (loading) {
                                UrnetworkDesktopConnection.State.STARTING
                            } else if (connected) {
                                UrnetworkDesktopConnection.State.CONNECTED
                            } else {
                                UrnetworkDesktopConnection.State.STOPPED
                            },
                            null,
                        ),
                        performance = performance,
                        onPerformanceChange = {
                            performance = it
                            true
                        },
                        services = UrnetworkDesktopServices(
                            selectedLocation = null,
                            locations = listOf(UrnetworkDesktopLocationItem(location, 15)),
                            locationLoad = UrnetworkServiceLoad.READY,
                            balanceLoad = UrnetworkServiceLoad.READY,
                            sharedTraffic = UrnetworkDesktopSharedTraffic(0, false),
                            sharedTrafficLoad = UrnetworkServiceLoad.READY,
                        ),
                        selectedLocation = selection,
                        locationQuery = UrnetworkDesktopLocationQuery(query) { query = it },
                        onLocationChange = {
                            selection = it
                            true
                        },
                    )
                }
            }
        }
        val viewport = assertLoadingViewport()
        runOnIdle { loading = false }
        waitForIdle()
        val scroll = onNodeWithTag("urnetwork_desktop_settings")
        val title = onNodeWithText(DesktopStrings.get("urnetwork_balance_title", "en"))
        title.assertIsDisplayed()
        onNodeWithText(DesktopStrings.get("urnetwork_balance_empty", "en")).assertIsDisplayed()
        val connectFirst = onNodeWithText(DesktopStrings.get("urnetwork_location_connect_first", "en"))
        connectFirst.assertIsDisplayed()
        onNodeWithTag("urnetwork-location-auto").assertDoesNotExist()
        saveComparisonScreenshot(viewport, "urnetwork-offline-360.png")
        runOnIdle {
            performance = UrnetworkDesktopPerformanceSettings()
            connected = true
        }
        showFirstCard(scroll, title)
        onNodeWithText(DesktopStrings.get("urnetwork_balance_empty", "en")).assertIsDisplayed()
        connectFirst.assertDoesNotExist()
        saveComparisonScreenshot(viewport, "urnetwork-ready-360.png")
        checkLocationSelection(scroll, location, { query }, { selection })
        onNodeWithTag("urnetwork_back").performClick()
        runOnIdle { assertEquals(1, backs) }
    }

    private fun ComposeUiTest.assertLoadingViewport(): SemanticsNodeInteraction {
        val viewport = onNodeWithTag("ur_screen_360").assertIsDisplayed()
        val bounds = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, bounds.right - bounds.left)
        assertEquals(720.dp, bounds.bottom - bounds.top)
        onNodeWithText("URnetwork").assertIsDisplayed()
        saveComparisonScreenshot(viewport, "urnetwork-loading-360.png")
        return viewport
    }

    private fun ComposeUiTest.showFirstCard(scroll: SemanticsNodeInteraction, title: SemanticsNodeInteraction) {
        scroll.performScrollToIndex(0)
        waitForIdle()
        mainClock.advanceTimeByFrame()
        waitForIdle()
        title.assertIsDisplayed()
    }

    private fun ComposeUiTest.checkLocationSelection(
        scroll: SemanticsNodeInteraction,
        location: UrnetworkDesktopLocationChoice,
        query: () -> String,
        selection: () -> UrnetworkDesktopLocationChoice?,
    ) {
        scroll.performScrollToNode(hasTestTag("urnetwork-location-search"))
        onNodeWithTag("urnetwork-location-search").assertIsDisplayed().performTextInput("Germany")
        runOnIdle { assertEquals("Germany", query()) }
        val locationTag = "urnetwork-location-${location.id}"
        scroll.performScrollToNode(hasTestTag(locationTag))
        onNodeWithTag(locationTag).assertIsDisplayed().performClick().assertIsSelected()
        runOnIdle { assertEquals(location, selection()) }
        onNodeWithTag("urnetwork-location-search").performTextClearance()
        scroll.performScrollToNode(hasTestTag("urnetwork-location-auto"))
        onNodeWithTag("urnetwork-location-auto").assertIsDisplayed().performClick().assertIsSelected()
        runOnIdle { assertEquals(null, selection()) }
    }
}
