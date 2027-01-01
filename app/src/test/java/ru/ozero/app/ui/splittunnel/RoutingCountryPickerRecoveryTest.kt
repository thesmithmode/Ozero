package ru.ozero.app.ui.splittunnel

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.shared.routing.RoutingRegionSelector
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingRegionSelection

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RoutingCountryPickerRecoveryTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun failedCountrySaveCanBeRetriedWithoutLosingPreviousSelection() {
        val initial = RoutingRegionSelection.select(RoutingConfig(), "CA", directAllowed = false)
        val config = mutableStateOf(initial)
        var attempts = 0
        compose.setContent {
            OzeroTheme {
                RoutingRegionSelector(
                    config.value,
                    directAllowed = false,
                    onChange = {
                        attempts++
                        if (attempts == 1) {
                            false
                        } else {
                            config.value = it
                            true
                        }
                    },
                    localizedText = { it },
                    tag = "region",
                    languageTag = "en",
                )
            }
        }
        compose.onNodeWithTag("region.open").performClick()
        compose.onNodeWithTag("region.search").performTextInput("US")
        compose.onNodeWithTag("region.country.US").performScrollTo().performClick()
        compose.onNodeWithText("routing_region_save_failed").assertExists()
        compose.runOnIdle { assertEquals(initial, config.value) }
        compose.onNodeWithTag("region.country.US").performScrollTo().performClick()
        compose.onNodeWithTag("region.dialog").assertDoesNotExist()
        compose.onNodeWithText("United States (US)").assertExists()
        compose.runOnIdle {
            assertEquals(2, attempts)
            assertEquals("us", RoutingRegionSelection.selectedCountry(config.value))
        }
    }

    @Test
    fun invalidSearchCanBeCorrectedAndCancelledBeforeSelectingAnotherCountry() {
        val initial = RoutingRegionSelection.select(RoutingConfig(), "CA", directAllowed = false)
        val config = mutableStateOf(initial)
        var saves = 0
        compose.setContent {
            OzeroTheme {
                RoutingRegionSelector(
                    config.value,
                    directAllowed = false,
                    onChange = {
                        config.value = it
                        saves++
                        true
                    },
                    localizedText = { it },
                    tag = "region",
                    languageTag = "en",
                )
            }
        }
        compose.onNodeWithTag("region.open").performClick()
        compose.onNodeWithTag("region.search").performTextInput("no-such-country")
        compose.onNodeWithText("routing_region_no_results").assertExists()
        compose.onNodeWithTag("region.search").performTextClearance()
        compose.onNodeWithTag("region.search").performTextInput("US")
        compose.onNodeWithText("routing_region_no_results").assertDoesNotExist()
        compose.onNodeWithTag("region.country.US").assertExists()
        compose.onNodeWithTag("region.cancel").performClick()
        compose.runOnIdle {
            assertEquals(initial, config.value)
            assertEquals(0, saves)
        }
        compose.onNodeWithTag("region.open").performClick()
        compose.onNodeWithTag("region.search").performTextInput("DE")
        compose.onNodeWithTag("region.country.DE").performScrollTo().performClick()
        compose.onNodeWithText("Germany (DE)").assertExists()
        compose.runOnIdle {
            assertEquals(1, saves)
            assertEquals("de", RoutingRegionSelection.selectedCountry(config.value))
        }
    }
}
