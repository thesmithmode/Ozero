package ru.ozero.app.ui.settings

import android.app.Application
import android.content.Context
import androidx.compose.ui.test.assertDoesNotExist
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.servers.ServersScreen
import ru.ozero.app.ui.servers.ServersScreenTestTags
import ru.ozero.app.ui.servers.ServersUiState
import ru.ozero.app.ui.servers.ServersViewModel
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.corestorage.entity.ServerEntity
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.SettingsModel

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w320dp-h700dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AutoModeLanguageAndServersScreenMatrixTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun autoModeScreenStateAndMoveMatrixUsesViewModelActions() {
        val priority = listOf(EngineId.WARP, EngineId.BYEDPI, EngineId.URNETWORK)
        val uiState = MutableStateFlow<SettingsUiState>(
            SettingsUiState.Content(
                SettingsModel.DEFAULT.copy(
                    engineAutoPriority = priority,
                    manualEngine = EngineId.WARP,
                ),
            ),
        )
        val viewModel = mockk<SettingsViewModel>(relaxed = true)
        every { viewModel.uiState } returns uiState

        composeRule.setContent {
            OzeroTheme {
                AutoModeSettingsScreen(onBack = {}, viewModel = viewModel)
            }
        }

        composeRule.onNodeWithTag(SettingsTestTags.AUTO_MODE_SCREEN).assertIsDisplayed()
        composeRule.onNodeWithTag(SettingsTestTags.AUTO_MODE_INACTIVE_WARNING).assertIsDisplayed()
        composeRule.onNodeWithTag(SettingsTestTags.AUTO_PRIORITY_UP_PREFIX + EngineId.WARP.name)
            .assertIsNotEnabled()
        composeRule.onNodeWithTag(SettingsTestTags.AUTO_PRIORITY_DOWN_PREFIX + EngineId.WARP.name)
            .performClick()
        composeRule.onNodeWithTag(SettingsTestTags.AUTO_PRIORITY_UP_PREFIX + EngineId.BYEDPI.name)
            .performClick()

        verify(exactly = 1) { viewModel.onMoveAutoPriority(priority, EngineId.WARP, 1) }
        verify(exactly = 1) { viewModel.onMoveAutoPriority(priority, EngineId.BYEDPI, -1) }

        composeRule.runOnIdle {
            uiState.value = SettingsUiState.Content(
                SettingsModel.DEFAULT.copy(engineAutoPriority = priority, manualEngine = null),
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(SettingsTestTags.AUTO_MODE_INACTIVE_WARNING).assertDoesNotExist()
        composeRule.onNodeWithTag(SettingsTestTags.AUTO_PRIORITY_DOWN_PREFIX + EngineId.URNETWORK.name)
            .assertIsNotEnabled()
    }

    @Test
    fun languageScreenSelectionMatrixTracksStateAndForwardsRequestedLocale() {
        val locales = listOf(
            null,
            SettingsModel.LOCALE_RU,
            SettingsModel.LOCALE_EN,
            SettingsModel.LOCALE_ZH_CN,
            SettingsModel.LOCALE_ES,
            SettingsModel.LOCALE_AR,
            SettingsModel.LOCALE_FR,
            SettingsModel.LOCALE_HI,
            SettingsModel.LOCALE_PT,
            SettingsModel.LOCALE_DE,
            SettingsModel.LOCALE_JA,
        )
        val uiState = MutableStateFlow<SettingsUiState>(
            SettingsUiState.Content(SettingsModel.DEFAULT.copy(uiLocaleTag = locales.first())),
        )
        val viewModel = mockk<SettingsViewModel>(relaxed = true)
        every { viewModel.uiState } returns uiState
        var backCount = 0
        composeRule.setContent {
            OzeroTheme {
                LanguageScreen(onBack = { backCount++ }, viewModel = viewModel)
            }
        }

        locales.forEach { selectedLocale ->
            composeRule.runOnIdle {
                uiState.value = SettingsUiState.Content(
                    SettingsModel.DEFAULT.copy(uiLocaleTag = selectedLocale),
                )
            }
            composeRule.waitForIdle()
            locales.forEach { locale ->
                val row = composeRule.onNodeWithTag(LanguageScreenTestTags.rowTag(locale))
                    .performScrollTo()
                    .assertIsDisplayed()
                if (locale == selectedLocale) row.assertIsSelected() else row.assertIsNotSelected()
            }
            composeRule.onNodeWithTag(LanguageScreenTestTags.rowTag(selectedLocale)).performClick()
            verify(exactly = 1) { viewModel.onUiLocaleSelect(selectedLocale) }
        }

        composeRule.onNodeWithTag(LanguageScreenTestTags.BACK).performClick()
        assertEquals(1, backCount)
    }

    @Test
    fun serversScreenLoadingEmptyAndContentActionsMatrix() {
        val entry = server("entry", "RU")
        val exit = server("exit", "DE")
        val uiState = MutableStateFlow<ServersUiState>(ServersUiState.Loading)
        val viewModel = mockk<ServersViewModel>(relaxed = true)
        every { viewModel.uiState } returns uiState
        val context = ApplicationProvider.getApplicationContext<Context>()
        var backCount = 0
        composeRule.setContent {
            OzeroTheme {
                ServersScreen(onBack = { backCount++ }, viewModel = viewModel)
            }
        }

        composeRule.onNodeWithTag(ServersScreenTestTags.LOADING).assertIsDisplayed()
        composeRule.runOnIdle { uiState.value = ServersUiState.Empty }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(ServersScreenTestTags.EMPTY).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.servers_empty)).assertIsDisplayed()

        composeRule.runOnIdle {
            uiState.value = ServersUiState.Content(
                servers = listOf(entry, exit),
                entryId = null,
                exitId = null,
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(ServersScreenTestTags.SAVE).assertIsNotEnabled()
        composeRule.onNodeWithTag(ServersScreenTestTags.CLEAR).assertIsNotEnabled()

        composeRule.runOnIdle {
            uiState.value = ServersUiState.Content(
                servers = listOf(entry, exit),
                entryId = entry.id,
                exitId = exit.id,
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(ServersScreenTestTags.ENTRY_DROPDOWN).performClick()
        composeRule.onNodeWithTag(ServersScreenTestTags.ENTRY_OPTION_PREFIX + exit.id).performClick()
        composeRule.onNodeWithTag(ServersScreenTestTags.EXIT_DROPDOWN).performClick()
        composeRule.onNodeWithTag(ServersScreenTestTags.EXIT_OPTION_PREFIX + entry.id).performClick()
        composeRule.onNodeWithTag(ServersScreenTestTags.SAVE).performClick()
        composeRule.onNodeWithTag(ServersScreenTestTags.CLEAR).performClick()
        composeRule.onNodeWithTag(ServersScreenTestTags.BACK).performClick()

        verify(exactly = 1) { viewModel.onEntrySelect(exit.id) }
        verify(exactly = 1) { viewModel.onExitSelect(entry.id) }
        verify(exactly = 1) { viewModel.onSavePair() }
        verify(exactly = 1) { viewModel.onClearPair() }
        assertEquals(1, backCount)
    }

    private fun server(id: String, country: String): ServerEntity = ServerEntity(
        id = id,
        country = country,
        role = "single",
        protocol = "vless",
        uri = "vless://$id@example.com:443",
        port = 443,
    )
}
