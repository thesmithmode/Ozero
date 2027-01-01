package ru.ozero.app.ui

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.settings.engines.UrnetworkEngineSettingsScreen
import ru.ozero.app.ui.settings.engines.UrnetworkEngineSettingsViewModel
import ru.ozero.app.ui.settings.engines.UrnetworkLocationsViewModel
import ru.ozero.app.ui.settings.engines.UrnetworkSettingsUiState
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.app.urnetwork.UrnetworkBalanceState
import ru.ozero.engineurnetwork.UrnetworkProvideNetworkMode
import ru.ozero.engineurnetwork.UrnetworkWindowType

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "en-w360dp-h1280dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AndroidUrnetworkOfflineSettingsScrollTest {
    @get:Rule val rule = createComposeRule()

    @Test fun shortViewportKeepsTheIpCheckReachable() = checkAt(480)

    @Test fun phoneViewportKeepsTheIpCheckReachable() = checkAt(720)

    @Test fun tallViewportShowsTheIpCheckWithoutScrolling() = checkAt(960)

    private fun checkAt(height: Int) {
        val settings = mockk<UrnetworkEngineSettingsViewModel>(relaxed = true)
        val locations = mockk<UrnetworkLocationsViewModel>(relaxed = true)
        every { locations.uiState } returns
            MutableStateFlow<UrnetworkSettingsUiState>(UrnetworkSettingsUiState.NotConnected)
        every { settings.insufficientBalance } returns MutableStateFlow(false)
        every { settings.fixedIpSize } returns MutableStateFlow(false)
        every { settings.allowDirect } returns MutableStateFlow(false)
        every { settings.windowType } returns MutableStateFlow(UrnetworkWindowType.AUTO)
        every { settings.provideNetworkMode } returns MutableStateFlow(UrnetworkProvideNetworkMode.WIFI)
        every { settings.balanceState } returns MutableStateFlow(UrnetworkBalanceState.INITIAL)
        val opened = mutableListOf<String>()
        val handler = object : UriHandler {
            override fun openUri(uri: String) {
                opened += uri
            }
        }
        rule.setContent {
            CompositionLocalProvider(LocalUriHandler provides handler) {
                OzeroTheme {
                    Box(Modifier.size(360.dp, height.dp).testTag("offline_viewport")) {
                        UrnetworkEngineSettingsScreen({}, {}, settings, locations)
                    }
                }
            }
        }
        val viewport = rule.onNodeWithTag("offline_viewport").assertIsDisplayed()
        val app = ApplicationProvider.getApplicationContext<Application>()
        val check = rule.onNodeWithText(app.getString(R.string.urnetwork_check_ip))
        if (height == 960) check.assertIsDisplayed()
        repeat(3) {
            if (!check.isDisplayed()) {
                viewport.performTouchInput { swipeUp(startY = this.height * 0.75f, endY = this.height * 0.22f) }
                rule.waitForIdle()
            }
        }
        rule.runOnIdle { assertEquals(emptyList<String>(), opened) }
        check.assertIsDisplayed().performTouchInput { click() }
        rule.runOnIdle { assertEquals(listOf("https://ur.io/ip"), opened) }
    }
}
