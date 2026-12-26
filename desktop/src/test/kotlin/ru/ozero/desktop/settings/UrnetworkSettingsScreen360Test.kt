package ru.ozero.desktop.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.UrnetworkLocationsComparisonFixture
import ru.ozero.app.ui.UrnetworkSettingsComparisonFixture
import ru.ozero.desktop.DesktopHeader
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopLocationChoice
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopLocationItem
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopPerformanceSettings
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopServices
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopSharedTraffic
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopWindow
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
    fun `unsupported and unaccepted state remains explicit at 360dp`() = runComposeUiTest {
        var accepted = 0
        setContent {
            OzeroDesktopTheme {
                Box(
                    Modifier.size(360.dp, 720.dp)
                        .background(MaterialTheme.colorScheme.background)
                        .testTag("ur_unavailable_360"),
                ) {
                    UrnetworkDesktopSettingsScreen(
                        termsAccepted = false,
                        runtimeSupported = false,
                        connection = UrnetworkDesktopConnection.Snapshot(
                            UrnetworkDesktopConnection.State.STOPPED, null,
                        ),
                        onAcceptTerms = {
                            accepted++
                            true
                        },
                    )
                }
            }
        }
        val viewport = onNodeWithTag("ur_unavailable_360").assertIsDisplayed()
        saveComparisonScreenshot(viewport, "urnetwork-unavailable-unaccepted-360.png")
        val scroll = onNodeWithTag("urnetwork_desktop_settings")
        scroll.performScrollToNode(hasTestTag("urnetwork_review_terms"))
        onNodeWithText("Условия ещё не подтверждены.").assertIsDisplayed()
        onNodeWithTag("urnetwork_review_terms").assertIsDisplayed()
        saveComparisonScreenshot(viewport, "urnetwork-unaccepted-terms-360.png")
        assertEquals(0, accepted)
    }

    @Test
    fun `offline and ready screens stay usable at 360dp`() = runComposeUiTest {
        var connected by mutableStateOf(false)
        var query by mutableStateOf("")
        var selection by mutableStateOf<UrnetworkDesktopLocationChoice?>(null)
        var performance by mutableStateOf(UrnetworkDesktopPerformanceSettings())
        var locationsLoaded by mutableStateOf(false)
        val location = UrnetworkDesktopLocationChoice(
            "11111111-1111-4111-8111-111111111111", "Germany", "country", "DE",
        )
        setContent {
            CompositionLocalProvider(LocalDesktopLanguageTag provides "en") {
                OzeroDesktopTheme {
                    Box(
                        Modifier.size(360.dp, 720.dp)
                            .background(MaterialTheme.colorScheme.background)
                            .testTag("ur_screen_360"),
                    ) {
                        Column {
                            DesktopHeader("URnetwork") {}
                            UrnetworkDesktopSettingsScreen(
                                modifier = Modifier.weight(1f),
                                termsAccepted = true,
                                runtimeSupported = true,
                                connection = UrnetworkDesktopConnection.Snapshot(
                                    if (connected) UrnetworkDesktopConnection.State.CONNECTED
                                    else UrnetworkDesktopConnection.State.STOPPED,
                                    null,
                                ),
                                onAcceptTerms = { false },
                                performance = performance,
                                onPerformanceChange = {
                                    performance = it
                                    true
                                },
                                services = UrnetworkDesktopServices(
                                    selectedLocation = null,
                                    locations = if (locationsLoaded) {
                                        listOf(UrnetworkDesktopLocationItem(location, 15))
                                    } else {
                                        emptyList()
                                    },
                                    locationLoad = UrnetworkServiceLoad.READY,
                                    balanceLoad = UrnetworkServiceLoad.READY,
                                    sharedTraffic = UrnetworkDesktopSharedTraffic(0, false),
                                    sharedTrafficLoad = UrnetworkServiceLoad.READY,
                                ),
                                selectedLocation = selection,
                                locationQuery = query,
                                onLocationQueryChange = { query = it },
                                onLocationChange = {
                                    selection = it
                                    true
                                },
                            )
                        }
                    }
                }
            }
        }
        val viewport = onNodeWithTag("ur_screen_360").assertIsDisplayed()
        val bounds = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, bounds.right - bounds.left)
        assertEquals(720.dp, bounds.bottom - bounds.top)
        val scroll = onNodeWithTag("urnetwork_desktop_settings")
        val title = onNodeWithText(DesktopStrings.get("urnetwork_balance_title", "en"))
        fun showFirstCard() {
            scroll.performScrollToIndex(0)
            waitForIdle()
            mainClock.advanceTimeByFrame()
            waitForIdle()
            title.assertIsDisplayed()
        }
        showFirstCard()
        val titleTop = title.getUnclippedBoundsInRoot().top
        onNodeWithText(DesktopStrings.get("urnetwork_balance_empty", "en")).assertIsDisplayed()
        val connectFirst = onNodeWithText(DesktopStrings.get("urnetwork_location_connect_first", "en"))
        connectFirst.assertIsDisplayed()
        saveComparisonScreenshot(viewport, "urnetwork-offline-360.png")
        scroll.performScrollToNode(hasTestTag("urnetwork-mode-quality"))
        onNodeWithTag("urnetwork-mode-quality")
            .performScrollTo().assertIsDisplayed().performClick().assertIsSelected()
        runOnIdle { assertEquals(UrnetworkDesktopWindow.QUALITY, performance.window) }
        scroll.performScrollToNode(hasTestTag("urnetwork_check_ip"))
        onNodeWithTag("urnetwork_check_ip").performScrollTo().assertIsDisplayed()
        runOnIdle {
            performance = UrnetworkDesktopPerformanceSettings()
            connected = true
        }
        showFirstCard()
        assertEquals(titleTop, title.getUnclippedBoundsInRoot().top)
        onNodeWithText(DesktopStrings.get("urnetwork_balance_empty", "en")).assertIsDisplayed()
        connectFirst.assertDoesNotExist()
        saveComparisonScreenshot(viewport, "urnetwork-ready-360.png")
        runOnIdle { locationsLoaded = true }
        scroll.performScrollToNode(hasTestTag("urnetwork-location-search"))
        onNodeWithTag("urnetwork-location-search").assertIsDisplayed().performTextInput("Germany")
        runOnIdle { assertEquals("Germany", query) }
        val locationTag = "urnetwork-location-${location.id}"
        scroll.performScrollToNode(hasTestTag(locationTag))
        onNodeWithTag(locationTag).assertIsDisplayed().performClick().assertIsSelected()
        runOnIdle { assertEquals(location, selection) }
        scroll.performScrollToNode(hasTestTag("urnetwork-location-auto"))
        onNodeWithTag("urnetwork-location-auto").assertIsDisplayed().performClick().assertIsSelected()
        runOnIdle { assertEquals(null, selection) }
    }
}
