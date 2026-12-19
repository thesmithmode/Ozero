package ru.ozero.app.ui.settings

import android.app.Application
import android.content.Context
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.cancel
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
import ru.ozero.app.ui.servers.ServersTestTags
import ru.ozero.app.ui.servers.ServersUiState
import ru.ozero.app.ui.servers.ServersViewModel
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.corestorage.dao.ServerDao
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
        composeRule.onAllNodesWithTag(SettingsTestTags.AUTO_MODE_INACTIVE_WARNING).assertCountEquals(0)
        composeRule.onNodeWithTag(SettingsTestTags.AUTO_PRIORITY_DOWN_PREFIX + EngineId.URNETWORK.name)
            .assertIsNotEnabled()
        composeRule.runOnIdle { uiState.value = SettingsUiState.Loading }
        composeRule.onNodeWithTag(SettingsTestTags.AUTO_MODE_SCREEN).assertIsDisplayed()
        composeRule.onNodeWithTag(SettingsTestTags.AUTO_PRIORITY_UP_PREFIX + EngineId.WARP.name).assertDoesNotExist()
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

        composeRule.onNodeWithTag(ServersTestTags.LOADING).assertIsDisplayed()
        composeRule.runOnIdle { uiState.value = ServersUiState.Empty }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(ServersTestTags.EMPTY).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.servers_empty)).assertIsDisplayed()

        composeRule.runOnIdle {
            uiState.value = ServersUiState.Content(
                servers = listOf(entry, exit),
                entryId = null,
                exitId = null,
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(ServersTestTags.SAVE).assertIsNotEnabled()
        composeRule.onNodeWithTag(ServersTestTags.CLEAR).assertIsNotEnabled()

        composeRule.runOnIdle {
            uiState.value = ServersUiState.Content(
                servers = listOf(entry, exit),
                entryId = entry.id,
                exitId = exit.id,
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(ServersTestTags.ENTRY_DROPDOWN).performClick()
        composeRule.onNodeWithTag(ServersTestTags.ENTRY_OPTION_PREFIX + exit.id).performClick()
        composeRule.onNodeWithTag(ServersTestTags.EXIT_DROPDOWN).performClick()
        composeRule.onNodeWithTag(ServersTestTags.EXIT_OPTION_PREFIX + entry.id).performClick()
        composeRule.onNodeWithTag(ServersTestTags.SAVE).performClick()
        composeRule.onNodeWithTag(ServersTestTags.CLEAR).performClick()
        composeRule.onNodeWithTag(ServersTestTags.BACK).performClick()

        verify(exactly = 1) { viewModel.onEntrySelect(exit.id) }
        verify(exactly = 1) { viewModel.onExitSelect(entry.id) }
        verify(exactly = 1) { viewModel.onSavePair() }
        verify(exactly = 1) { viewModel.onClearPair() }
        assertEquals(1, backCount)
    }

    @Test
    @Config(qualifiers = "w540dp-h900dp-mdpi")
    fun pairPreviewAndActionsFollowProtocolChangesRemovalAndReselection() {
        val first = server("first", "DE")
        val second = server("second", "NL")
        val replacement = server("alternative", "FI")
        val rows = MutableStateFlow(listOf(first, second, replacement))
        val dao = mockk<ServerDao>(relaxed = true)
        every { dao.observeAll() } returns rows
        val model = composeRule.runOnUiThread { ServersViewModel(dao) }
        val context = ApplicationProvider.getApplicationContext<Context>()
        val save = composeRule.onNodeWithTag(ServersTestTags.SAVE)
        val clear = composeRule.onNodeWithTag(ServersTestTags.CLEAR)
        val unset = composeRule.onNodeWithText(context.getString(R.string.servers_preview_unset))
        fun select(entry: Boolean, id: String) {
            val menu = if (entry) ServersTestTags.ENTRY_DROPDOWN else ServersTestTags.EXIT_DROPDOWN
            val prefix = if (entry) ServersTestTags.ENTRY_OPTION_PREFIX else ServersTestTags.EXIT_OPTION_PREFIX
            composeRule.onNodeWithTag(menu).performClick()
            composeRule.onNodeWithTag(prefix + id).performClick()
            composeRule.onNodeWithTag(prefix + id).assertDoesNotExist()
        }
        fun unavailable() {
            unset.assertExists()
            save.assertIsNotEnabled()
            clear.assertIsNotEnabled()
        }
        fun preview(exit: ServerEntity) = composeRule.onNodeWithText(
            context.getString(
                R.string.servers_preview_format,
                first.country,
                first.protocol,
                exit.country,
                exit.protocol,
            ),
        )
        try {
            composeRule.setContent { OzeroTheme { ServersScreen(onBack = {}, viewModel = model) } }
            select(true, first.id)
            unavailable()
            select(false, first.id)
            unavailable()
            select(false, second.id)
            preview(second).assertIsDisplayed()
            save.assertIsEnabled()
            clear.assertIsEnabled()
            composeRule.runOnIdle { rows.value = listOf(first, second.copy(protocol = "other"), replacement) }
            unavailable()
            preview(second).assertDoesNotExist()
            composeRule.runOnIdle { rows.value = listOf(first.copy(protocol = "other"), second, replacement) }
            unavailable()
            composeRule.runOnIdle { rows.value = listOf(first, replacement) }
            unavailable()
            coVerify(exactly = 0) { dao.updateSelectedPair(any(), any(), any()) }
            select(false, replacement.id)
            preview(replacement).assertIsDisplayed()
            save.performClick()
            coVerify(exactly = 1) { dao.updateSelectedPair(first.id, replacement.id, clear = false) }
            composeRule.runOnIdle { rows.value = emptyList() }
            composeRule.onNodeWithTag(ServersTestTags.EMPTY).assertExists()
            save.assertDoesNotExist()
            clear.assertDoesNotExist()
            composeRule.runOnIdle { rows.value = listOf(replacement, first) }
            preview(replacement).assertIsDisplayed()
            clear.performClick()
            coVerify(exactly = 1) { dao.updateSelectedPair(first.id, replacement.id, clear = true) }
            coVerify(exactly = 2) { dao.updateSelectedPair(any(), any(), any()) }
        } finally {
            model.viewModelScope.cancel()
        }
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
