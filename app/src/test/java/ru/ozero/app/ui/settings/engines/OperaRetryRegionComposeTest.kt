package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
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
import ru.ozero.enginescore.settings.SettingsModel

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w420dp-h1100dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OperaRetryRegionComposeTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun retryUsesSelectedRegionAndLoadingHidesRetry() {
        val vm = mockk<OperaEngineSettingsViewModel>(relaxed = true)
        every { vm.saveFailure } returns MutableStateFlow(null)
        val settings = MutableStateFlow(SettingsModel.DEFAULT.copy(operaRegion = "AS"))
        val servers = MutableStateFlow(OperaEngineSettingsViewModel.ServerListState(region = "AS", failed = true))
        every { vm.settings } returns settings
        every { vm.servers } returns servers
        rule.setContent { OzeroTheme { OperaEngineSettingsScreen(onBack = {}, viewModel = vm) } }

        val app = ApplicationProvider.getApplicationContext<Application>()
        val retry = app.getString(R.string.opera_test_servers)
        val failure = app.getString(R.string.opera_servers_load_error)
        val checking = app.getString(R.string.opera_checking_servers)
        val empty = app.getString(R.string.opera_servers_empty)
        rule.onNodeWithText(failure).performScrollTo().assertIsDisplayed()
        rule.onNodeWithText(retry).performScrollTo().performClick()
        verify(exactly = 1) { vm.checkServers("AS") }
        rule.runOnIdle { servers.value = OperaEngineSettingsViewModel.ServerListState(region = "AS", loading = true) }
        rule.onNodeWithText(checking).performScrollTo().assertIsDisplayed()
        rule.onNodeWithText(retry).assertDoesNotExist()
        rule.onNodeWithText(failure).assertDoesNotExist()
        rule.runOnIdle { servers.value = OperaEngineSettingsViewModel.ServerListState(region = "AS") }
        rule.onNodeWithText(empty).performScrollTo().assertIsDisplayed()
        rule.onNodeWithText(retry).assertDoesNotExist()
        verify(exactly = 1) { vm.checkServers("AS") }
    }
}
