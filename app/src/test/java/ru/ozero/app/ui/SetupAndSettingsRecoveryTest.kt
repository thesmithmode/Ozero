package ru.ozero.app.ui

import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import android.app.Activity
import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.backup.BackupPreview
import ru.ozero.app.ui.backup.BackupReceipt
import ru.ozero.app.ui.backup.BackupScreen
import ru.ozero.app.ui.backup.BackupTestTags
import ru.ozero.app.ui.backup.BackupUiState
import ru.ozero.app.ui.backup.BackupViewModel
import ru.ozero.app.ui.onboarding.OnboardingContent
import ru.ozero.app.ui.settings.LanguageScreenTestTags
import ru.ozero.app.ui.settings.SettingsUiState
import ru.ozero.app.ui.settings.SettingsViewModel
import ru.ozero.app.ui.splittunnel.AppRow
import ru.ozero.app.ui.splittunnel.SplitTunnelTestTags
import ru.ozero.app.ui.splittunnel.SplitTunnelUiState
import ru.ozero.app.ui.splittunnel.SplitTunnelViewModel
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.corebackup.BackupCategory
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SplitTunnelMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w600dp-h1024dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SetupAndSettingsRecoveryTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val owner = object : ViewModelStoreOwner {
        override val viewModelStore = ViewModelStore()
    }

    @Composable
    private fun TestScreen(content: @Composable () -> Unit) {
        CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
            OzeroTheme { content() }
        }
    }

    private inline fun <reified V : ViewModel> register(model: V) {
        val factory = object : ViewModelProvider.Factory {
            override fun <T : ViewModel> create(modelClass: Class<T>): T = requireNotNull(modelClass.cast(model))
        }
        rule.runOnUiThread { ViewModelProvider(owner, factory)[V::class.java] }
    }

    private fun text(id: Int) = rule.onNodeWithText(rule.activity.getString(id))

    private fun backupModel(
        state: MutableStateFlow<BackupUiState> = MutableStateFlow(BackupUiState.Idle),
    ): BackupViewModel = mockk {
        every { uiState } returns state
        every { preview } returns MutableStateFlow<BackupPreview?>(null)
        every { receipt } returns MutableStateFlow<BackupReceipt?>(null)
        every { durableBlocked } returns MutableStateFlow(false)
        every { setDocumentHostAttached(match { it.isNotBlank() }, any()) } returns Unit
    }

    private fun render(screen: TopScreen, back: () -> Unit) {
        val main = mockk<MainViewModel>()
        val destination = RootNavigationDestination(
            screen = screen,
            onBack = back,
            onConnectClick = { error("Unexpected connect") },
            onOpenEngineParams = { error("Unexpected engine settings") },
            destinations = emptyMap(),
        )
        rule.setContent { TestScreen { RootNavigationScreens(destination, main) } }
    }

    @Test
    @Config(qualifiers = "w420dp-h900dp-mdpi")
    fun largeTypeStacksNavigationWhileKeepingTheCurrentOnboardingPage() {
        val backup = backupModel()
        register(backup)
        val scale = mutableStateOf(1f)
        val page = mutableIntStateOf(0)
        var skipped = -1
        rule.setContent {
            TestScreen {
                CompositionLocalProvider(LocalDensity provides Density(1f, scale.value)) {
                    OnboardingContent(
                        pageIndex = page.intValue,
                        currentLocaleTag = null,
                        onLocaleSelect = {},
                        onNext = { page.intValue++ },
                        onSkip = { skipped = page.intValue },
                        onFinish = { error("Unexpected finish") },
                    )
                }
            }
        }
        val next = rule.onNodeWithTag("onboarding_next")
        val skip = rule.onNodeWithTag("onboarding_skip")
        next.performClick()
        text(R.string.onboarding_title_1).assertIsDisplayed()
        rule.runOnIdle { scale.value = 1.5f }
        text(R.string.onboarding_title_1).performScrollTo().assertIsDisplayed()
        val upper = skip.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val lower = next.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(upper.bottom <= lower.top)
        skip.performClick()
        rule.runOnIdle { assertEquals(1, skipped) }
    }

    @Test
    fun onboardingRestoresSystemLanguageAndFinishesAfterPermissions() {
        val backup = backupModel()
        register(backup)
        val locale = mutableStateOf<String?>(null)
        val page = mutableIntStateOf(0)
        val events = mutableListOf<String>()
        val restoration = StateRestorationTester(rule)
        restoration.setContent {
            TestScreen {
                OnboardingContent(
                    pageIndex = page.intValue,
                    currentLocaleTag = locale.value,
                    onLocaleSelect = {
                        locale.value = it
                        events += "locale:$it"
                    },
                    onNext = { page.intValue++ },
                    onSkip = { events += "skip" },
                    onFinish = { events += "finish" },
                )
            }
        }
        fun language(value: String) = rule.onNodeWithTag("onboarding_locale_$value")
        language("system").assertIsSelected()
        language("zh-CN").performScrollTo().performClick()
        language("zh-CN").assertIsSelected()
        language("system").assertIsNotSelected()
        language("ja").performScrollTo().performClick()
        restoration.emulateSavedInstanceStateRestore()
        language("ja").assertIsSelected()
        language("system").performScrollTo().performClick()
        language("system").assertIsSelected()
        rule.onNodeWithTag("onboarding_next").performClick()
        text(R.string.onboarding_title_1).assertIsDisplayed()
        rule.runOnIdle { page.intValue = 3 }
        text(R.string.onboarding_title_3).assertIsDisplayed()
        rule.onNodeWithTag("onboarding_mode_simple").assertDoesNotExist()
        rule.onNodeWithTag("onboarding_next").assertDoesNotExist()
        rule.onNodeWithTag("onboarding_finish").performClick()
        rule.runOnIdle {
            assertEquals(
                listOf("locale:zh-CN", "locale:ja", "locale:null", "finish"),
                events,
            )
        }
    }

    @Test
    @Config(qualifiers = "w320dp-h720dp-mdpi")
    fun importProgressCanCompleteAfterPagingAwayWithoutTriggeringNavigation() {
        val importState = MutableStateFlow<BackupUiState>(BackupUiState.Idle)
        val backup = backupModel(importState)
        register(backup)
        val page = mutableIntStateOf(2)
        var next = 0
        var skips = 0
        rule.setContent {
            TestScreen {
                OnboardingContent(
                    pageIndex = page.intValue,
                    currentLocaleTag = "en",
                    onLocaleSelect = {},
                    onNext = {
                        next++
                        page.intValue++
                    },
                    onSkip = { skips++ },
                    onFinish = { error("Unexpected finish") },
                )
            }
        }
        text(R.string.backup_import_button).assertIsEnabled()
        rule.runOnIdle { importState.value = BackupUiState.InProgress }
        text(R.string.backup_import_button).assertDoesNotExist()
        rule.onNodeWithTag("onboarding_next").performClick()
        text(R.string.onboarding_title_3).assertIsDisplayed()
        rule.runOnIdle { importState.value = BackupUiState.Idle }
        text(R.string.onboarding_title_3).assertIsDisplayed()
        rule.runOnIdle { page.intValue = 2 }
        text(R.string.backup_import_button).assertIsEnabled()
        text(R.string.backup_export_button).assertDoesNotExist()
        rule.onNodeWithTag("onboarding_skip").performClick()
        rule.runOnIdle {
            assertEquals(1, next)
            assertEquals(1, skips)
            assertEquals(2, page.intValue)
        }
    }

    @Test
    fun onboardingRestoresImportOnlyStepBetweenInformationPages() {
        val backup = backupModel()
        register(backup)
        val page = mutableIntStateOf(1)
        var skips = 0
        val restoration = StateRestorationTester(rule)
        restoration.setContent {
            TestScreen {
                OnboardingContent(
                    pageIndex = page.intValue,
                    currentLocaleTag = null,
                    onLocaleSelect = {},
                    onNext = { page.intValue++ },
                    onSkip = { skips++ },
                    onFinish = { error("Early completion") },
                )
            }
        }
        text(R.string.onboarding_title_1).assertIsDisplayed()
        rule.onNodeWithTag("onboarding_next").performClick()
        text(R.string.onboarding_title_2).assertIsDisplayed()
        val attachment = slot<String>()
        verify(exactly = 1) { backup.setDocumentHostAttached(capture(attachment), true) }
        restoration.emulateSavedInstanceStateRestore()
        verifyOrder {
            backup.setDocumentHostAttached(attachment.captured, true)
            backup.setDocumentHostAttached(attachment.captured, false)
            backup.setDocumentHostAttached(attachment.captured, true)
        }
        text(R.string.backup_import_button).assertIsDisplayed().assertIsEnabled()
        text(R.string.backup_export_button).assertDoesNotExist()
        text(R.string.backup_warning).assertDoesNotExist()
        text(R.string.backup_title).assertDoesNotExist()
        rule.onNodeWithTag("onboarding_next").performClick()
        text(R.string.onboarding_title_3).assertIsDisplayed()
        rule.onNodeWithTag("onboarding_skip").performClick()
        rule.runOnIdle {
            assertEquals(3, page.intValue)
            assertEquals(1, skips)
        }
    }

    @Test
    fun standaloneBackupOffersBothActionsAndKeepsBackAvailableDuringImport() {
        val state = MutableStateFlow<BackupUiState>(BackupUiState.Idle)
        val backup = backupModel(state)
        register(backup)
        var backs = 0
        render(TopScreen.Backup) { backs++ }
        text(R.string.backup_warning).assertIsDisplayed()
        text(R.string.backup_export_button).assertIsEnabled()
        text(R.string.backup_import_button).assertIsEnabled()
        rule.runOnIdle { state.value = BackupUiState.InProgress }
        text(R.string.backup_export_button).assertDoesNotExist()
        text(R.string.backup_import_button).assertDoesNotExist()
        rule.onNodeWithContentDescription(rule.activity.getString(R.string.settings_back)).performClick()
        rule.runOnIdle { assertEquals(1, backs) }
    }

    @Test
    fun emptyAppSearchRecoversWithCachedIconAndHidesRowsForLocalBypass() {
        val empty = SplitTunnelUiState.Content(SplitTunnelMode.BLOCKLIST, "browser", emptyList())
        val state = MutableStateFlow<SplitTunnelUiState>(empty)
        val model = mockk<SplitTunnelViewModel>(relaxed = true)
        every { model.uiState } returns state
        register(model)
        var backs = 0
        render(TopScreen.SplitTunnel) { backs++ }
        rule.onNodeWithTag(SplitTunnelTestTags.EMPTY).assertIsDisplayed()
        text(R.string.split_tunnel_no_apps).assertIsDisplayed()
        val app = AppRow("org.example.browser", "Browser", false, false, ImageBitmap(16, 16))
        rule.runOnIdle { state.value = empty.copy(apps = listOf(app)) }
        rule.onNodeWithTag(SplitTunnelTestTags.EMPTY).assertDoesNotExist()
        val row = hasTestTag(SplitTunnelTestTags.APP_ROW_PREFIX + app.packageName)
        rule.onNode(isToggleable() and hasAnyAncestor(row)).performClick()
        verify(exactly = 1) { model.onToggleApp(app.packageName, true, SplitTunnelMode.BLOCKLIST) }
        coVerify(exactly = 0) { model.loadIcon(any()) }
        rule.runOnIdle { state.value = empty.copy(mode = SplitTunnelMode.BYPASS_LAN) }
        text(R.string.split_tunnel_mode_bypass_lan_description).assertIsDisplayed()
        rule.onNode(row).assertDoesNotExist()
        rule.onNodeWithTag(SplitTunnelTestTags.SEARCH).assertDoesNotExist()
        rule.onNodeWithTag(SplitTunnelTestTags.BACK).performClick()
        rule.runOnIdle { assertEquals(1, backs) }
    }

    @Test
    fun languageScreenTracksPersistedSelectionAndForwardsSystemDefault() {
        val state = MutableStateFlow<SettingsUiState>(SettingsUiState.Loading)
        val settings = mockk<SettingsViewModel>(relaxed = true)
        every { settings.uiState } returns state
        register(settings)
        var backs = 0
        render(TopScreen.Language) { backs++ }
        val system = rule.onNodeWithTag(LanguageScreenTestTags.rowTag(null))
        system.assertIsSelected()
        val english = rule.onNodeWithTag(LanguageScreenTestTags.rowTag(SettingsModel.LOCALE_EN))
        english.performClick()
        verify(exactly = 1) { settings.onUiLocaleSelect(SettingsModel.LOCALE_EN) }
        rule.runOnIdle {
            state.value = SettingsUiState.Content(SettingsModel(uiLocaleTag = SettingsModel.LOCALE_EN))
        }
        english.assertIsSelected()
        system.performClick()
        verify(exactly = 1) { settings.onUiLocaleSelect(null) }
        rule.onNodeWithTag(LanguageScreenTestTags.BACK).performClick()
        rule.runOnIdle { assertEquals(1, backs) }
    }

    @Test
    fun documentPickerCancellationDiscardsExportSelectionAndImportUsesOnlyTheReturnedUri() {
        val model = backupModel()
        val output = Uri.parse("content://example.invalid/export")
        val input = Uri.parse("content://example.invalid/import")
        val cancelledCategories = BackupCategory.ALL - BackupCategory.GENERAL_SETTINGS
        val outputCategories = BackupCategory.ALL - BackupCategory.DNS_HOSTS
        val requests = mutableListOf<String?>()
        val activity = rule.activity
        var result: Uri? = null
        val picker = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(
                    requestCode: Int,
                    contract: ActivityResultContract<I, O>,
                    input: I,
                    options: ActivityOptionsCompat?,
                ) {
                    requests += contract.createIntent(activity, input).action
                    val code = if (result == null) Activity.RESULT_CANCELED else Activity.RESULT_OK
                    check(dispatchResult(requestCode, code, Intent().setData(result)))
                }
            }
        }
        rule.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker) {
                OzeroTheme { BackupScreen(onBack = {}, viewModel = model) }
            }
        }
        val attachment = slot<String>()
        verify(exactly = 1) { model.setDocumentHostAttached(capture(attachment), true) }
        val documentOwner = attachment.captured
        every { model.requestExportDocument(documentOwner) } returnsMany listOf(1L, 3L)
        every { model.requestImportDocument(documentOwner) } returnsMany listOf(2L, 4L)
        every { model.completeExportDocument(any(), null, cancelledCategories, documentOwner) } returns Unit
        every { model.completeImportDocument(any(), null, documentOwner) } returns Unit
        every { model.completeExportDocument(any(), output, outputCategories, documentOwner) } returns Unit
        every { model.completeImportDocument(any(), input, documentOwner) } returns Unit
        val general = BackupTestTags.CATEGORY_CHECKBOX_PREFIX + BackupCategory.GENERAL_SETTINGS.name
        val dns = BackupTestTags.CATEGORY_CHECKBOX_PREFIX + BackupCategory.DNS_HOSTS.name
        text(R.string.backup_export_button).performClick()
        rule.onNodeWithTag(general).performClick()
        rule.onNodeWithTag(BackupTestTags.CATEGORY_CONFIRM).performClick()
        text(R.string.backup_import_button).performClick()
        rule.waitForIdle()
        verify(exactly = 1) { model.completeExportDocument(any(), null, cancelledCategories, documentOwner) }
        verify(exactly = 1) { model.completeImportDocument(any(), null, documentOwner) }
        verify(exactly = 0) { model.export(any(), any(), any()) }
        verify(exactly = 0) { model.beginImport(any(), any()) }

        rule.runOnIdle { result = output }
        text(R.string.backup_export_button).performClick()
        rule.onNodeWithTag(dns).performClick()
        rule.onNodeWithTag(BackupTestTags.CATEGORY_CONFIRM).performClick()
        rule.runOnIdle { result = input }
        text(R.string.backup_import_button).performClick()
        rule.waitForIdle()
        verify(exactly = 2) { model.requestExportDocument(documentOwner) }
        verify(exactly = 2) { model.requestImportDocument(documentOwner) }
        verify(exactly = 1) { model.completeExportDocument(any(), output, outputCategories, documentOwner) }
        verify(exactly = 1) { model.completeImportDocument(any(), input, documentOwner) }
        verify(exactly = 0) { model.export(any(), any(), any()) }
        verify(exactly = 0) { model.beginImport(any(), any()) }
        verifyOrder {
            model.requestExportDocument(documentOwner)
            model.completeExportDocument(any(), null, cancelledCategories, documentOwner)
            model.requestImportDocument(documentOwner)
            model.completeImportDocument(any(), null, documentOwner)
            model.requestExportDocument(documentOwner)
            model.completeExportDocument(any(), output, outputCategories, documentOwner)
            model.requestImportDocument(documentOwner)
            model.completeImportDocument(any(), input, documentOwner)
        }
        val actions = listOf(Intent.ACTION_CREATE_DOCUMENT, Intent.ACTION_OPEN_DOCUMENT)
        assertEquals(actions + actions, requests)
    }
}
