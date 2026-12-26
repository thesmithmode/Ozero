package ru.ozero.app.ui.backup

import android.app.Application
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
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
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.corebackup.BackupCategory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w320dp-h700dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BackupCategoryImportComposeTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun importSelectionAndCancellationAreBoundToEachPreview() {
        val available = setOf(BackupCategory.GENERAL_SETTINGS, BackupCategory.WARP)
        val preview = MutableStateFlow<BackupPreview?>(BackupPreview(41L, available))
        val viewModel = mockk<BackupViewModel>(relaxed = true)
        every { viewModel.uiState } returns MutableStateFlow(BackupUiState.PendingImport(available))
        every { viewModel.preview } returns preview
        every { viewModel.receipt } returns MutableStateFlow(null)
        every { viewModel.durableBlocked } returns MutableStateFlow(false)
        composeRule.setContent {
            OzeroTheme { BackupScreen(onBack = {}, viewModel = viewModel) }
        }

        val general = BackupTestTags.CATEGORY_CHECKBOX_PREFIX + BackupCategory.GENERAL_SETTINGS.name
        val warp = BackupTestTags.CATEGORY_CHECKBOX_PREFIX + BackupCategory.WARP.name
        val masque = BackupTestTags.CATEGORY_CHECKBOX_PREFIX + BackupCategory.MASQUE.name
        composeRule.onNodeWithTag(general).assertIsOn().performClick()
        composeRule.onNodeWithTag(warp).performScrollTo().assertIsOn().performClick()
        composeRule.onNodeWithTag(warp).assertIsOff()
        composeRule.onNodeWithTag(masque).performScrollTo().assertIsNotEnabled()
        composeRule.onNodeWithTag(BackupTestTags.CATEGORY_CONFIRM).assertIsNotEnabled()
        composeRule.onNodeWithTag(warp).performScrollTo().performClick()
        composeRule.onNodeWithTag(BackupTestTags.CATEGORY_CONFIRM).performClick()
        verify(exactly = 1) { viewModel.confirmPreview(41L, setOf(BackupCategory.WARP)) }

        composeRule.runOnIdle { preview.value = BackupPreview(42L, available) }
        composeRule.onNodeWithTag(general).performScrollTo().assertIsOn()
        composeRule.onNodeWithTag(warp).performScrollTo().assertIsOn()
        composeRule.onNodeWithTag(BackupTestTags.CATEGORY_CANCEL).performClick()
        verify(exactly = 1) { viewModel.cancelPreview(42L) }
        verify(exactly = 0) { viewModel.confirmPreview(42L, any()) }
    }
}
