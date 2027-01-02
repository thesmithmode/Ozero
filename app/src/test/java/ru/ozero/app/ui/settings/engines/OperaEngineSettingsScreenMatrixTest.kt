package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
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
import ru.ozero.engineopera.OperaProxyServer
import ru.ozero.enginescore.settings.SettingsModel

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w320dp-h700dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OperaEngineSettingsScreenMatrixTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `stale region servers stay hidden until current region results arrive`() {
        val vm = mockk<OperaEngineSettingsViewModel>(relaxed = true)
        every { vm.saveFailure } returns MutableStateFlow(null)
        val model = MutableStateFlow(SettingsModel.DEFAULT.copy(operaRegion = "EU", operaServerAddress = null))
        val stale = OperaProxyServer("JP", "Japan", "stale.example", "192.0.2.1", 443, 12L)
        val current = OperaProxyServer("DE", "Germany", "current.example", "192.0.2.2", 443, 30L)
        val servers = MutableStateFlow(
            OperaEngineSettingsViewModel.ServerListState(region = "AS", servers = listOf(stale)),
        )
        every { vm.settings } returns model
        every { vm.servers } returns servers
        composeRule.setContent { OzeroTheme { OperaEngineSettingsScreen(onBack = {}, viewModel = vm) } }
        val app = ApplicationProvider.getApplicationContext<Application>()
        composeRule.onNodeWithText(app.getString(R.string.opera_checking_servers)).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText(stale.host).assertDoesNotExist()
        verify { vm.checkServers("EU") }

        composeRule.runOnIdle {
            servers.value = OperaEngineSettingsViewModel.ServerListState(region = "EU", servers = listOf(current))
        }
        composeRule.onNodeWithText(app.getString(R.string.opera_checking_servers)).assertDoesNotExist()
        composeRule.onNodeWithText(current.host).performScrollTo().performClick()
        verify(exactly = 1) { vm.selectServerAddress(current.selection, "EU") }
    }

    @Test
    fun `server loading matrix covers stale loading failure empty and grouped results`() {
        val vm = mockk<OperaEngineSettingsViewModel>(relaxed = true)
        every { vm.saveFailure } returns MutableStateFlow(null)
        val model = MutableStateFlow(SettingsModel.DEFAULT.copy(operaRegion = "EU", operaServerAddress = null))
        val servers = MutableStateFlow(OperaEngineSettingsViewModel.ServerListState(region = "EU", loading = true))
        every { vm.settings } returns model
        every { vm.servers } returns servers
        composeRule.setContent { OzeroTheme { OperaEngineSettingsScreen(onBack = {}, viewModel = vm) } }
        val app = ApplicationProvider.getApplicationContext<Application>()
        val checking = app.getString(R.string.opera_checking_servers)
        val failure = app.getString(R.string.opera_servers_load_error)
        val empty = app.getString(R.string.opera_servers_empty)
        val retry = app.getString(R.string.opera_test_servers)

        val states = listOf(
            OperaEngineSettingsViewModel.ServerListState(region = "EU", loading = true) to checking,
            OperaEngineSettingsViewModel.ServerListState(region = "AS", servers = emptyList()) to checking,
            OperaEngineSettingsViewModel.ServerListState(region = "EU", failed = true) to failure,
            OperaEngineSettingsViewModel.ServerListState(region = "EU") to empty,
            OperaEngineSettingsViewModel.ServerListState(
                region = "EU",
                servers = listOf(
                    OperaProxyServer("DE", "Germany", "one.example", "192.0.2.1", 443, 12L),
                    OperaProxyServer("DE", "Germany", "two.example", "192.0.2.2", 443, null),
                ),
            ) to "Germany (2)",
        )
        states.forEachIndexed { index, (serverState, expected) ->
            composeRule.runOnIdle { servers.value = serverState }
            composeRule.waitForIdle()
            composeRule.onNodeWithText(expected).assertIsDisplayed()
            if (index == 2) composeRule.onNodeWithText(retry).assertIsDisplayed()
            if (index != 2) composeRule.onAllNodesWithText(retry).assertCountEquals(0)
        }
        verify { vm.checkServers("EU") }
    }
}
