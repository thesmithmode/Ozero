package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.app.ui.utils.formatBytes
import ru.ozero.app.urnetwork.UrnetworkBalanceState
import ru.ozero.engineurnetwork.UrnetworkProvideNetworkMode
import ru.ozero.engineurnetwork.UrnetworkWindowType
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "en-w600dp-h1600dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UrnetworkLiveStateComposeTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun reconnectRefreshesWarningTrafficAndLocationActionsWithoutRemounting() {
        val old = FakeLocationToken("DE", "Bavaria")
        val current = FakeLocationToken("FR", "Brittany")
        fun ready(token: FakeLocationToken, name: String) = UrnetworkSettingsUiState.Ready(
            countries = emptyList(),
            regions = listOf(UrnetworkLocationItem(token, name, name, token.countryCode.orEmpty(), "", 1)),
            cities = emptyList(), bestMatches = emptyList(), selectedLocation = token, providePaused = false,
        )
        val session = MutableStateFlow<UrnetworkSettingsUiState>(ready(old, "Bavaria"))
        val warning = MutableStateFlow(false)
        val traffic = MutableStateFlow(2048L)
        val settings = mockk<UrnetworkEngineSettingsViewModel>(relaxed = true)
        val locations = mockk<UrnetworkLocationsViewModel>(relaxed = true)
        every { locations.uiState } returns session
        every { locations.searchQuery } returns MutableStateFlow("")
        every { settings.insufficientBalance } returns warning
        every { settings.windowType } returns MutableStateFlow(UrnetworkWindowType.AUTO)
        every { settings.fixedIpSize } returns MutableStateFlow(false)
        every { settings.allowDirect } returns MutableStateFlow(false)
        every { settings.provideNetworkMode } returns MutableStateFlow(UrnetworkProvideNetworkMode.WIFI)
        every { settings.balanceState } returns MutableStateFlow(UrnetworkBalanceState.INITIAL)
        every { settings.sharedTrafficBytes } returns traffic
        var trafficOpens = 0
        rule.setContent {
            OzeroTheme { UrnetworkEngineSettingsScreen({}, { trafficOpens++ }, settings, locations) }
        }
        val app = ApplicationProvider.getApplicationContext<Application>()
        val best = app.getString(R.string.urnetwork_location_best_available)
        val trafficTitle = app.getString(R.string.urnetwork_shared_traffic_title)
        val connectFirst = app.getString(R.string.urnetwork_location_connect_first)
        rule.onNodeWithText("Bavaria").assertExists()
        rule.onNodeWithTag("urnetwork_insufficient_balance_banner").assertDoesNotExist()
        rule.runOnIdle {
            session.value = UrnetworkSettingsUiState.NotConnected
            warning.value = true
            traffic.value = 8192L
        }
        rule.onNodeWithText("Bavaria").assertDoesNotExist()
        rule.onNodeWithText(connectFirst).assertExists()
        rule.onNodeWithTag("urnetwork_insufficient_balance_banner").assertExists()
        rule.onNodeWithText(formatBytes(0L)).assertExists()
        rule.runOnIdle {
            session.value = ready(current, "Brittany")
            warning.value = false
        }
        rule.onNodeWithTag("urnetwork_insufficient_balance_banner").assertDoesNotExist()
        rule.onNodeWithText(connectFirst).assertDoesNotExist()
        rule.onNodeWithText("Bavaria").assertDoesNotExist()
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Brittany"))
        rule.onNodeWithText("Brittany").performClick()
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(best))
        rule.onNodeWithText(best).performClick()
        verify(exactly = 1) { locations.selectLocation(current) }
        verify(exactly = 1) { locations.selectLocation(null) }
        verify(exactly = 0) { locations.selectLocation(old) }
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(trafficTitle))
        rule.onNodeWithText(formatBytes(8192L)).assertExists()
        rule.onNodeWithText(trafficTitle).performClick()
        rule.runOnIdle { assertEquals(1, trafficOpens) }
    }

    @Test
    fun sharedCardUpdatesWarningCounterAndAvailabilityTogether() {
        val available = mutableStateOf(false)
        var checks = 0
        var trafficOpens = 0
        rule.setContent {
            OzeroTheme {
                UrnetworkSettingsCard(
                    state = UrnetworkSettingsState(
                        provide = null, trafficTitle = "Traffic", trafficValue = if (available.value) "8 KB" else "0 B",
                        trafficExtra = if (available.value) "Updated" else "Waiting",
                        trafficSecondaryColor = !available.value, trafficTag = "traffic_value",
                        modeLabels = UrnetworkModeLabels(
                            "Mode", listOf("auto" to "Auto"), "Choose mode", "Fixed IP", "Anonymous",
                        ),
                        selectedMode = "auto", fixedIp = false, allowDirect = false,
                        checkIpLabel = "Check IP", checkIpTag = "check_ip", checkIpEnabled = available.value,
                        checkIpWarning = if (available.value) null else "Connect before checking IP",
                    ),
                    actions = UrnetworkSettingsActions(
                        openTraffic = { trafficOpens++ }, selectMode = {}, toggleFixedIp = {},
                        toggleAllowDirect = {}, checkIp = { checks++ },
                    ),
                )
            }
        }
        rule.onNodeWithTag("traffic_value", useUnmergedTree = true).assertTextEquals("0 B")
        rule.onNodeWithText("0 B").assertExists()
        rule.onNodeWithText("Waiting").assertExists()
        rule.onNodeWithText("Connect before checking IP").assertExists()
        rule.onNodeWithTag("check_ip").assertIsNotEnabled()
        rule.onNodeWithText("Traffic").performClick()
        rule.runOnIdle { available.value = true }
        rule.onNodeWithText("0 B").assertDoesNotExist()
        rule.onNodeWithText("Waiting").assertDoesNotExist()
        rule.onNodeWithText("Connect before checking IP").assertDoesNotExist()
        rule.onNodeWithText("8 KB").assertExists()
        rule.onNodeWithTag("traffic_value", useUnmergedTree = true).assertTextEquals("8 KB")
        rule.onNodeWithText("Updated").assertExists()
        rule.onNodeWithTag("check_ip").performClick()
        rule.runOnIdle {
            assertEquals(1, checks)
            assertEquals(1, trafficOpens)
        }
    }
}
