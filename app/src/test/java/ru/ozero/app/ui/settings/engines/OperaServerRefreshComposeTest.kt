package ru.ozero.app.ui.settings.engines

import android.app.Application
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
import ru.ozero.engineopera.OperaProxyServer
import ru.ozero.enginescore.settings.SettingsModel

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w320dp-h700dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OperaServerRefreshComposeTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun refreshedServerRowsSelectTheirCurrentAddress() {
        val viewModel = mockk<OperaEngineSettingsViewModel>(relaxed = true)
        every { viewModel.saveFailure } returns MutableStateFlow(null)
        val settings = MutableStateFlow(SettingsModel.DEFAULT.copy(operaRegion = "EU", operaServerAddress = null))
        val first = OperaProxyServer("DE", "Germany", "old.example", "192.0.2.1", 443, 12L)
        val replacement = OperaProxyServer("DE", "Germany", "new.example", "192.0.2.2", 443, 30L)
        val servers = MutableStateFlow(
            OperaEngineSettingsViewModel.ServerListState(region = "EU", servers = listOf(first)),
        )
        every { viewModel.settings } returns settings
        every { viewModel.servers } returns servers
        compose.setContent { OzeroTheme { OperaEngineSettingsScreen(onBack = {}, viewModel = viewModel) } }
        compose.onNodeWithText(first.host).performScrollTo().performClick()
        verify(exactly = 1) { viewModel.selectServerAddress(first.selection, "EU") }
        compose.runOnIdle {
            settings.value = settings.value.copy(operaServerAddress = first.selection)
            servers.value = servers.value.copy(servers = listOf(replacement))
        }
        compose.onNodeWithText(first.host).assertDoesNotExist()
        compose.onNodeWithText(replacement.host).performScrollTo().performClick()
        verify(exactly = 1) { viewModel.selectServerAddress(replacement.selection, "EU") }
        compose.runOnIdle { settings.value = settings.value.copy(operaServerAddress = replacement.selection) }
        val context = ApplicationProvider.getApplicationContext<Application>()
        compose.onNodeWithText(context.getString(R.string.opera_selected_server, replacement.address)).assertExists()
        compose.onNodeWithText(context.getString(R.string.opera_auto_selection)).assertExists()
    }
}
