package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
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
import ru.ozero.app.urnetwork.UrnetworkBalanceState
import ru.ozero.engineurnetwork.UrnetworkProvideNetworkMode
import ru.ozero.engineurnetwork.UrnetworkWindowType

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "en-w600dp-h1600dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UrnetworkOwnerReplacementComposeTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun replacingOwnersDispatchesLocationAndModeToCurrentInstances() {
        val oldToken = FakeLocationToken("DE")
        val newToken = FakeLocationToken("DE")
        fun locations(token: FakeLocationToken): UrnetworkLocationsViewModel {
            val vm = mockk<UrnetworkLocationsViewModel>(relaxed = true)
            val item = UrnetworkLocationItem(token, "Germany", "Germany", "DE", "", 1)
            every { vm.uiState } returns MutableStateFlow(
                UrnetworkSettingsUiState.Ready(listOf(item), emptyList(), emptyList(), emptyList(), null, false),
            )
            every { vm.searchQuery } returns MutableStateFlow("")
            return vm
        }
        fun settings(): UrnetworkEngineSettingsViewModel {
            val vm = mockk<UrnetworkEngineSettingsViewModel>(relaxed = true)
            every { vm.insufficientBalance } returns MutableStateFlow(false)
            every { vm.windowType } returns MutableStateFlow(UrnetworkWindowType.AUTO)
            every { vm.fixedIpSize } returns MutableStateFlow(false)
            every { vm.allowDirect } returns MutableStateFlow(false)
            every { vm.provideNetworkMode } returns MutableStateFlow(UrnetworkProvideNetworkMode.WIFI)
            every { vm.balanceState } returns MutableStateFlow(UrnetworkBalanceState.INITIAL)
            every { vm.sharedTrafficBytes } returns MutableStateFlow(0L)
            return vm
        }
        val oldLocations = locations(oldToken)
        val newLocations = locations(newToken)
        val oldSettings = settings()
        val newSettings = settings()
        val activeLocations = mutableStateOf(oldLocations)
        val activeSettings = mutableStateOf(oldSettings)
        rule.setContent {
            OzeroTheme { UrnetworkEngineSettingsScreen({}, {}, activeSettings.value, activeLocations.value) }
        }
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Germany"))
        rule.onNodeWithText("Germany").performClick()
        verify(exactly = 1) { oldLocations.selectLocation(match { it === oldToken }) }
        rule.runOnIdle {
            activeLocations.value = newLocations
            activeSettings.value = newSettings
        }
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Germany"))
        rule.onNodeWithText("Germany").performClick()
        verify(exactly = 1) { newLocations.selectLocation(match { it === newToken }) }
        verify(exactly = 1) { oldLocations.selectLocation(any()) }
        val context = ApplicationProvider.getApplicationContext<Application>()
        val quality = context.getString(R.string.urnetwork_mode_quality)
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(quality))
        rule.onNodeWithText(quality).performClick()
        verify(exactly = 1) { newSettings.selectWindowType(UrnetworkWindowType.QUALITY) }
        verify(exactly = 0) { oldSettings.selectWindowType(any()) }
    }
}
