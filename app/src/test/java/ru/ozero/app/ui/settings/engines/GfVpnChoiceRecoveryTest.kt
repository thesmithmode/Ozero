package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.viewModelScope
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.commonvpn.TunnelController
import ru.ozero.enginegfvpn.GfVpnBundledSdk
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.GfVpnOptions
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h1300dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GfVpnChoiceRecoveryTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val tunnel = TunnelController()
    private val repository = FakeSettingsRepo()
    private lateinit var model: GfVpnSettingsViewModel
    private var exits = 0

    @After
    fun release() {
        if (::model.isInitialized) model.viewModelScope.cancel()
    }

    private fun screen(): StateRestorationTester {
        val restoration = StateRestorationTester(rule)
        rule.runOnIdle { model = GfVpnSettingsViewModel(repository, tunnel) }
        restoration.setContent {
            OzeroTheme {
                GfVpnSettingsScreen(onBack = { exits++ }, onOpenSplitTunnel = {}, viewModel = model)
            }
        }
        rule.waitForIdle()
        return restoration
    }

    private fun icon(id: Int) = rule.onNodeWithContentDescription(rule.activity.getString(id))
    private fun text(id: Int) = rule.onNodeWithText(rule.activity.getString(id))
    private fun auto() = rule.onAllNodesWithText(rule.activity.getString(R.string.gfvpn_auto))
    private fun options() = rule.runOnIdle { model.settings.value.gfVpnOptions }

    @Test
    fun restoringSettingsRechecksBundledRuntimeAvailabilityWithoutChangingPreferences() {
        mockkStatic(GfVpnBundledSdk::class)
        try {
            every { GfVpnBundledSdk.isAvailable(any()) } returns false
            val restoration = screen()
            text(R.string.gfvpn_missing).assertExists()
            text(R.string.gfvpn_installed).assertDoesNotExist()
            every { GfVpnBundledSdk.isAvailable(any()) } returns true
            restoration.emulateSavedInstanceStateRestore()
            text(R.string.gfvpn_missing).assertDoesNotExist()
            text(R.string.gfvpn_installed).assertExists()
            assertEquals(0, repository.gfVpnOptionsUpdates.size)
        } finally {
            unmockkStatic(GfVpnBundledSdk::class)
        }
    }

    @Test
    fun startingTunnelDismissesOpenTransportMenuWithoutSavingAChoice() {
        screen()
        icon(R.string.gfvpn_advanced_title).performClick()
        auto()[0].performClick()
        rule.onNodeWithText("Meek").assertExists()
        rule.runOnIdle { tunnel.onProbing(EngineId.GFVPN) }
        text(R.string.gfvpn_disconnect_to_edit).assertExists()
        rule.onNodeWithText("Meek").assertDoesNotExist()
        auto()[0].assertIsNotEnabled()
        assertEquals(0, repository.gfVpnOptionsUpdates.size)
    }

    @Test
    fun countryGroupSurvivesNavigationAndReturningToAutomaticRemovesTheGroupPicker() {
        screen()
        val japan = Locale("", "JP").displayCountry
        val country = rule.activity.getString(R.string.gfvpn_country_entry, "🇯🇵", japan, 4)
        rule.onNodeWithText(country).performScrollTo().performClick()
        assertEquals("JP", options().serverSelection)
        text(R.string.gfvpn_any_server).performScrollTo().performClick()
        rule.onNodeWithText("JP15").performClick()
        assertEquals("JP15", options().serverSelection)
        icon(R.string.gfvpn_advanced_title).performClick()
        icon(R.string.settings_back).performClick()
        assertEquals(0, exits)
        rule.onNodeWithText("JP15").performScrollTo().performClick()
        text(R.string.gfvpn_any_server).performClick()
        assertEquals("JP", options().serverSelection)
        text(R.string.gfvpn_auto).performScrollTo().performClick()
        text(R.string.gfvpn_server).assertDoesNotExist()
        assertEquals("auto", options().serverSelection)
        icon(R.string.settings_back).performClick()
        rule.runOnIdle { assertEquals(1, exits) }
    }

    @Test
    fun managedTransportTemporarilyOwnsLimitsAndManualValuesReturnAfterRestoration() {
        val restoration = screen()
        icon(R.string.gfvpn_advanced_title).performClick()
        auto().assertCountEquals(4)
        auto()[1].performClick()
        rule.onNodeWithText("3").performClick()
        auto()[1].performClick()
        rule.onNodeWithText("7").performClick()
        auto()[1].performClick()
        text(R.string.gfvpn_disabled).performClick()
        val manual = GfVpnOptions(simultaneousConnections = 3, maxConcurrentAttempts = 7, rotation = "false")
        assertEquals(manual, options())
        text(R.string.gfvpn_auto).performClick()
        rule.onNodeWithText("VK-TURN").performClick()
        text(R.string.gfvpn_managed_options).assertExists()
        auto().assertCountEquals(3)
        repeat(3) { auto()[it].assertIsNotEnabled() }
        assertEquals(GfVpnOptions(transport = "VKT"), options().effective())
        restoration.emulateSavedInstanceStateRestore()
        rule.onNodeWithText("VK-TURN").performClick()
        rule.onNodeWithText("Hysteria 2").performClick()
        assertEquals(manual.copy(transport = "H2"), options())
        rule.onNodeWithText("3").assertIsEnabled()
        rule.onNodeWithText("7").assertIsEnabled()
        text(R.string.gfvpn_disabled).assertIsEnabled()
        text(R.string.gfvpn_managed_options).assertDoesNotExist()
    }

    @Test
    fun startingTunnelLocksAdvancedSwitchesAndDisconnectUnlocksWithoutLosingChanges() {
        screen()
        icon(R.string.gfvpn_advanced_title).performClick()
        val switches = rule.onAllNodes(isToggleable())
        switches.assertCountEquals(3)
        switches[0].assertIsOn().performClick()
        switches[1].assertIsOn().performClick()
        switches[2].assertIsOff().performClick()
        val changed = GfVpnOptions(autoUpdate = false, cachedNodes = false, bypassLocalServices = true)
        assertEquals(changed, options())
        rule.runOnIdle { tunnel.onProbing(EngineId.GFVPN) }
        text(R.string.gfvpn_disconnect_to_edit).assertExists()
        repeat(3) { switches[it].assertIsNotEnabled() }
        rule.runOnIdle { tunnel.reset() }
        text(R.string.gfvpn_disconnect_to_edit).assertDoesNotExist()
        switches[0].assertIsEnabled().assertIsOff()
        switches[1].assertIsEnabled().assertIsOff()
        switches[2].assertIsEnabled().assertIsOn().performClick()
        assertEquals(changed.copy(bypassLocalServices = false), options())
        assertEquals(4, repository.gfVpnOptionsUpdates.size)
    }

    @Test
    fun whitelistLocksAllFourChoicesAndReliabilityRestoresTheSavedTransport() {
        screen()
        icon(R.string.gfvpn_advanced_title).performClick()
        auto()[0].performClick()
        rule.onNodeWithText("Meek").performClick()
        auto()[0].performClick()
        rule.onNodeWithText("4").performClick()
        val manual = GfVpnOptions(transport = "MK", simultaneousConnections = 4)
        assertEquals(manual, options())
        icon(R.string.settings_back).performClick()
        text(R.string.gfvpn_whitelist).performClick()
        assertEquals(manual.copy(serverSelection = "whitelist-ru"), options())
        icon(R.string.gfvpn_advanced_title).performClick()
        auto().assertCountEquals(4)
        repeat(4) { auto()[it].assertIsNotEnabled() }
        rule.onNodeWithText("Meek").assertDoesNotExist()
        icon(R.string.settings_back).performClick()
        text(R.string.gfvpn_reliability).performClick()
        assertEquals(manual.copy(serverSelection = "reliability"), options())
        icon(R.string.gfvpn_advanced_title).performClick()
        rule.onNodeWithText("Meek").assertIsEnabled()
        rule.onNodeWithText("4").assertIsEnabled()
        text(R.string.gfvpn_managed_options).assertDoesNotExist()
    }
}
