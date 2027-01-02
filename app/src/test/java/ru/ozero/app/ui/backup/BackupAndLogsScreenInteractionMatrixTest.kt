package ru.ozero.app.ui.backup

import android.app.Application
import android.content.Context
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.core.app.ActivityOptionsCompat
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ApplicationProvider
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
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
import ru.ozero.app.logging.LogEntry
import ru.ozero.app.logging.LogLevel
import ru.ozero.app.ui.logs.LogFooterActions
import ru.ozero.app.ui.logs.LogFooterState
import ru.ozero.app.ui.logs.LogVisualColors
import ru.ozero.app.ui.logs.LogsScreen
import ru.ozero.app.ui.logs.LogsScreenTestTags
import ru.ozero.app.ui.logs.LogsUiState
import ru.ozero.app.ui.logs.LogsViewModel
import ru.ozero.app.ui.logs.SharedLogFooter
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.corebackup.BackupCategory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w320dp-h700dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BackupAndLogsScreenInteractionMatrixTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun backupScreenStateMatrixControlsAvailableActionsAndImportSelection() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val uiState = MutableStateFlow<BackupUiState>(BackupUiState.Idle)
        val preview = MutableStateFlow<BackupPreview?>(null)
        val receipt = MutableStateFlow<BackupReceipt?>(null)
        val durableBlocked = MutableStateFlow(false)
        val viewModel = mockk<BackupViewModel>()
        val owner = slot<String>()
        val picker = RecordingPicker()
        every { viewModel.setDocumentHostAttached(capture(owner), true) } just Runs
        every { viewModel.setDocumentHostAttached(match { owner.isCaptured && it == owner.captured }, false) } just Runs
        every { viewModel.uiState } returns uiState
        every { viewModel.preview } returns preview
        every { viewModel.receipt } returns receipt
        every { viewModel.durableBlocked } returns durableBlocked
        var importOnly by mutableStateOf(false)
        var showTopBar by mutableStateOf(true)
        var showWarning by mutableStateOf(true)
        composeRule.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker) {
                OzeroTheme {
                    BackupScreen(
                        onBack = {},
                        viewModel = viewModel,
                        importOnly = importOnly,
                        showTopBar = showTopBar,
                        showWarning = showWarning,
                    )
                }
            }
        }

        composeRule.onNodeWithText(context.getString(R.string.backup_title)).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.backup_warning)).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.backup_export_button)).performClick()
        composeRule.onNodeWithText(context.getString(R.string.backup_select_export_title)).assertIsDisplayed()
        composeRule.onNodeWithTag(BackupTestTags.CATEGORY_CANCEL).performClick()
        composeRule.onAllNodesWithText(context.getString(R.string.backup_select_export_title)).assertCountEquals(0)

        assertTrue(owner.isCaptured && owner.captured.isNotBlank())
        verify(exactly = 1) { viewModel.setDocumentHostAttached(owner.captured, true) }
        assertDocumentAdmissionIsRequired(context, viewModel, owner.captured, picker)

        composeRule.runOnIdle {
            importOnly = true
            showTopBar = false
            showWarning = false
        }
        composeRule.waitForIdle()
        composeRule.onAllNodesWithText(context.getString(R.string.backup_title)).assertCountEquals(0)
        composeRule.onAllNodesWithText(context.getString(R.string.backup_warning)).assertCountEquals(0)
        composeRule.onAllNodesWithText(context.getString(R.string.backup_export_button)).assertCountEquals(0)
        composeRule.onNodeWithText(context.getString(R.string.backup_import_button)).assertIsDisplayed()

        // An idle screen can coexist with two unacknowledged durable receipts.
        // The picker must stay unavailable until one receipt is acknowledged.
        composeRule.runOnIdle {
            importOnly = false
            durableBlocked.value = true
        }
        composeRule.onNodeWithText(context.getString(R.string.backup_export_button)).assertIsNotEnabled()
        composeRule.onNodeWithText(context.getString(R.string.backup_import_button)).assertIsNotEnabled()
        composeRule.runOnIdle {
            importOnly = true
            durableBlocked.value = false
        }
        composeRule.onNodeWithText(context.getString(R.string.backup_import_button)).assertIsEnabled()

        composeRule.runOnIdle {
            uiState.value = BackupUiState.InProgress
            durableBlocked.value = true
        }
        composeRule.waitForIdle()
        composeRule.onAllNodesWithText(context.getString(R.string.backup_export_button)).assertCountEquals(0)
        composeRule.onAllNodesWithText(context.getString(R.string.backup_import_button)).assertCountEquals(0)

        assertPendingImportRequiresReceiptCapacity(viewModel, uiState, preview, durableBlocked)
    }

    private fun assertDocumentAdmissionIsRequired(
        context: Context,
        viewModel: BackupViewModel,
        owner: String,
        picker: RecordingPicker,
    ) {
        // A request can become unavailable after a button was rendered. Neither
        // action may launch a document picker without admission from the model.
        every { viewModel.requestImportDocument(owner) } returns null
        every { viewModel.requestExportDocument(owner) } returns null
        composeRule.onNodeWithText(context.getString(R.string.backup_import_button)).performClick()
        verify(exactly = 1) { viewModel.requestImportDocument(owner) }
        assertEquals(0, picker.launches)
        composeRule.onNodeWithText(context.getString(R.string.backup_export_button)).performClick()
        composeRule.onNodeWithTag(BackupTestTags.CATEGORY_CONFIRM).performClick()
        verify(exactly = 1) { viewModel.requestExportDocument(owner) }
        assertEquals(0, picker.launches)
        composeRule.onAllNodesWithText(context.getString(R.string.backup_select_export_title)).assertCountEquals(0)
    }

    private class RecordingPicker : ActivityResultRegistryOwner {
        var launches = 0
            private set

        override val activityResultRegistry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?,
            ) {
                launches++
            }
        }
    }

    private fun assertPendingImportRequiresReceiptCapacity(
        viewModel: BackupViewModel,
        uiState: MutableStateFlow<BackupUiState>,
        preview: MutableStateFlow<BackupPreview?>,
        durableBlocked: MutableStateFlow<Boolean>,
    ) {
        val available = setOf(BackupCategory.GENERAL_SETTINGS)
        val previewId = 42L
        composeRule.runOnIdle {
            uiState.value = BackupUiState.PendingImport(available)
            preview.value = BackupPreview(previewId, available)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(
            BackupTestTags.CATEGORY_CHECKBOX_PREFIX + BackupCategory.GENERAL_SETTINGS.name,
        ).assertIsDisplayed()
        composeRule.onNodeWithTag(
            BackupTestTags.CATEGORY_CHECKBOX_PREFIX + BackupCategory.WARP.name,
        ).assertIsNotEnabled()
        val confirm = composeRule.onNodeWithTag(BackupTestTags.CATEGORY_CONFIRM)
        confirm.assertIsNotEnabled()
        verify(exactly = 0) { viewModel.confirmPreview(any(), any()) }
        every { viewModel.confirmPreview(previewId, available) } just Runs
        composeRule.runOnIdle { durableBlocked.value = false }
        confirm.assertIsEnabled().performClick()
        verify(exactly = 1) { viewModel.confirmPreview(previewId, available) }
        verify(exactly = 0) { viewModel.confirmImport(any()) }
    }

    @Test
    fun replacementWarningFollowsTheEffectiveSelectionAndNeverAppearsDuringExport() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val warning = context.getString(R.string.backup_singbox_replace_warning)
        val available = mutableStateOf(setOf(BackupCategory.GENERAL_SETTINGS, BackupCategory.SINGBOX))
        var importing by mutableStateOf(false)
        val confirmed = mutableListOf<Set<BackupCategory>>()
        composeRule.setContent {
            OzeroTheme {
                CategoryPickerDialog(
                    title = "Fixture",
                    available = available.value,
                    initiallySelected = setOf(BackupCategory.GENERAL_SETTINGS, BackupCategory.SINGBOX),
                    warnSingboxReplacement = importing,
                    onConfirm = { confirmed += it },
                    onDismiss = {},
                )
            }
        }

        composeRule.onAllNodesWithText(warning).assertCountEquals(0)
        composeRule.runOnIdle { importing = true }
        composeRule.onNodeWithText(warning).assertExists()
        val box = composeRule.onNodeWithTag(BackupTestTags.CATEGORY_CHECKBOX_PREFIX + BackupCategory.SINGBOX.name)
        box.performScrollTo().performClick()
        composeRule.onAllNodesWithText(warning).assertCountEquals(0)
        box.performScrollTo().performClick()
        composeRule.onNodeWithText(warning).assertExists()
        composeRule.runOnIdle { available.value = setOf(BackupCategory.GENERAL_SETTINGS) }
        composeRule.onAllNodesWithText(warning).assertCountEquals(0)
        composeRule.onNodeWithTag(BackupTestTags.CATEGORY_CONFIRM).performClick()
        assertEquals(listOf(setOf(BackupCategory.GENERAL_SETTINGS)), confirmed)
    }

    @Test
    fun logsScreenActionMatrixForwardsFiltersClearAndBack() {
        val state = MutableStateFlow(
            LogsUiState(
                entries = listOf(
                    LogEntry(1L, LogLevel.INFO, "Engine", 7, "connected"),
                    LogEntry(2L, LogLevel.ERROR, "Network", 7, "request failed"),
                ),
            ),
        )
        val viewModel = mockk<LogsViewModel>(relaxed = true)
        every { viewModel.uiState } returns state
        var backCount = 0
        composeRule.setContent {
            OzeroTheme {
                LogsScreen(onBack = { backCount++ }, viewModel = viewModel)
            }
        }

        composeRule.onNodeWithTag(LogsScreenTestTags.filterChip("Engine")).performClick()
        composeRule.onNodeWithTag(LogsScreenTestTags.filterChip(LogLevel.WARN.name)).performClick()
        composeRule.onNodeWithTag(LogsScreenTestTags.CLEAR_TOP).performClick()
        composeRule.onNodeWithTag(LogsScreenTestTags.BACK).performClick()

        verify(exactly = 1) { viewModel.onTagFilter("Engine") }
        verify(exactly = 1) { viewModel.onLevelFilter(LogLevel.WARN.name) }
        verify(exactly = 1) { viewModel.clear() }
        assertEquals(1, backCount)
        composeRule.onNodeWithTag(LogsScreenTestTags.logRow(state.value.entries.first())).assertIsDisplayed()
    }

    @Test
    fun sharedLogFooterKeepsIndependentActionsAndCountVisibleAtLargeText() {
        var state by mutableStateOf(
            LogFooterState(
                count = "0 / 2",
                exportLabel = "Export",
                clearLabel = "Clear",
                exportEnabled = false,
                clearEnabled = true,
            ),
        )
        var fontScale by mutableStateOf(1f)
        val actions = mutableListOf<String>()
        val colors = LogVisualColors(
            selectedBackground = Color.DarkGray,
            selectedText = Color.White,
            secondaryText = Color.White,
            border = Color.Gray,
            time = Color.White,
            component = Color.White,
            message = Color.White,
            panel = Color.Black,
        )
        composeRule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, fontScale)) {
                OzeroTheme {
                    SharedLogFooter(
                        state = state,
                        actions = LogFooterActions({ actions += "export" }, { actions += "clear" }),
                        colors = colors,
                        dangerColor = Color.Red,
                    )
                }
            }
        }

        val export = composeRule.onNodeWithText("Export")
        val clear = composeRule.onNodeWithText("Clear")
        composeRule.onNodeWithText("0 / 2").assertIsDisplayed()
        export.assertIsNotEnabled()
        clear.assertIsEnabled().performClick()
        composeRule.runOnIdle {
            assertEquals(listOf("clear"), actions)
            state = state.copy(count = "0 / 0", clearEnabled = false)
        }
        composeRule.onNodeWithText("0 / 0").assertIsDisplayed()
        export.assertIsNotEnabled()
        clear.assertIsNotEnabled()

        composeRule.runOnIdle {
            assertEquals(listOf("clear"), actions)
            state = state.copy(count = "2 / 2", exportEnabled = true, clearEnabled = true)
            fontScale = 2f
        }
        val count = composeRule.onNodeWithText("2 / 2").assertIsDisplayed()
        export.assertIsDisplayed().assertIsEnabled()
        clear.assertIsDisplayed().assertIsEnabled()
        val countBounds = count.fetchSemanticsNode().boundsInRoot
        assertTrue(countBounds.bottom <= export.fetchSemanticsNode().boundsInRoot.top + 0.5f)
        assertTrue(countBounds.bottom <= clear.fetchSemanticsNode().boundsInRoot.top + 0.5f)
        export.performClick()
        clear.performClick()
        composeRule.runOnIdle { assertEquals(listOf("clear", "export", "clear"), actions) }
    }
}
