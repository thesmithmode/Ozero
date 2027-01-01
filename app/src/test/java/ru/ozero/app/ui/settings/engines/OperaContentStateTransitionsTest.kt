package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w600dp-h1200dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OperaContentStateTransitionsTest {
    @get:Rule val rule = createComposeRule()

    private val labels = OperaLabels(
        "Summary", "Auto", "Region", "Selection", "Automatic", "Servers", "Loading",
        "Failure", "Retry", "Empty", listOf("EU" to "Europe", "US" to "America"),
        listOf("FIRST" to "First", "FAST" to "Fast"), "Selected server",
    )

    @Test
    fun loadingTakesPrecedenceOverFailureAndHidesPreviousServers() {
        val loading = mutableStateOf(true)
        var retries = 0
        rule.setContent {
            OzeroTheme {
                OperaSettingsContent(
                    labels, false, "EU", "FIRST", null, loading.value, true,
                    listOf(OperaServerItem("US", "old-host", "192.0.2.1", "old")),
                    {}, {}, {}, {}, { retries++ }, saveError = "Save error",
                )
            }
        }
        rule.onNodeWithText("Save error").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Loading").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Failure").assertDoesNotExist()
        rule.onNodeWithText("Retry").assertDoesNotExist()
        rule.onNodeWithText("old-host").assertDoesNotExist()
        rule.runOnIdle { loading.value = false }
        rule.onNodeWithText("Failure").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("old-host").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Retry").performScrollTo().performClick()
        assertEquals(1, retries)
    }

    @Test
    fun selectionIndicatorsFollowHostUpdatesAndManualSelectionRestoresAutomaticStrategy() {
        val region = mutableStateOf("EU")
        val selection = mutableStateOf("FIRST")
        val address = mutableStateOf<String?>(null)
        val events = mutableListOf<String>()
        rule.setContent {
            OzeroTheme {
                OperaSettingsContent(
                    labels, false, region.value, selection.value, address.value, false, false,
                    listOf(OperaServerItem("US", "host", "192.0.2.2", "server-id")),
                    {},
                    {
                        region.value = it
                        events += "region:$it"
                    },
                    {
                        selection.value = it
                        events += "strategy:$it"
                    },
                    {
                        address.value = it
                        events += "server:$it"
                    },
                    {},
                )
            }
        }
        rule.onNodeWithText("Europe").assertIsSelected()
        rule.onNodeWithText("America").assertIsNotSelected().performClick()
        rule.onNodeWithText("America").assertIsSelected()
        rule.onNodeWithText("Fast").performClick().assertIsSelected()
        rule.onNodeWithText("host").performScrollTo().performClick()
        rule.onNodeWithText("Automatic").performScrollTo().assertIsNotSelected()
        rule.onNodeWithText("Fast").assertDoesNotExist()
        rule.onNodeWithText("Automatic").performClick().assertIsSelected()
        rule.onNodeWithText("Fast").performScrollTo().assertIsSelected()
        assertEquals(listOf("region:US", "strategy:FAST", "server:server-id", "server:null"), events)
    }

    @Test
    fun saveErrorClearsWithoutChangingSelectedServerOrAvailableActions() {
        val error = mutableStateOf<String?>("Save error")
        val events = mutableListOf<String?>()
        rule.setContent {
            OzeroTheme {
                OperaSettingsContent(
                    labels, false, "EU", "FIRST", "server-id", false, false,
                    listOf(OperaServerItem("US", "host", "192.0.2.1", "server-id")),
                    {}, {}, {}, { events += it }, {}, saveError = error.value,
                )
            }
        }
        rule.onNodeWithText("Save error").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Selected server").performScrollTo().assertIsDisplayed()
        rule.runOnIdle { error.value = null }
        rule.onNodeWithText("Save error").assertDoesNotExist()
        rule.onNodeWithText("Selected server").assertIsDisplayed()
        rule.onNodeWithText("host").performScrollTo().performClick()
        assertEquals(listOf("server-id"), events)
    }
}
