package ru.ozero.app.ui.backup

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w480dp-h1050dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BackupReceiptReplacementComposeTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun replacingVisibleReceiptCancelsItsNoticeAndDismissesOnlyTheReplacement() {
        val receipt = MutableStateFlow<BackupReceipt?>(BackupReceipt(1L, BackupUiState.ExportSuccess))
        val model = mockk<BackupViewModel>(relaxed = true)
        every { model.uiState } returns MutableStateFlow(BackupUiState.Idle)
        every { model.preview } returns MutableStateFlow(null)
        every { model.receipt } returns receipt
        every { model.durableBlocked } returns MutableStateFlow(false)
        compose.setContent { OzeroTheme { BackupScreen(onBack = {}, viewModel = model) } }

        val exportMessage = compose.activity.getString(R.string.backup_export_success)
        val importMessage = compose.activity.getString(R.string.backup_import_success)
        compose.onNodeWithText(exportMessage).assertExists()
        compose.runOnIdle { receipt.value = BackupReceipt(2L, BackupUiState.ImportSuccess) }
        compose.onNodeWithText(exportMessage).assertDoesNotExist()
        compose.onNodeWithText(importMessage).assertExists()
        verify(exactly = 0) { model.dismissReceipt(1L) }
        verify(exactly = 0) { model.dismissReceipt(2L) }

        compose.mainClock.advanceTimeBy(6_000)
        compose.onNodeWithText(importMessage).assertDoesNotExist()
        verify(exactly = 0) { model.dismissReceipt(1L) }
        verify(exactly = 1) { model.dismissReceipt(2L) }
    }
}
