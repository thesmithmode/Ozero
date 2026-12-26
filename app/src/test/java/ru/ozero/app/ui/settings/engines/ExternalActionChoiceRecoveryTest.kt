package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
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
import ru.ozero.app.R
import ru.ozero.app.ui.settings.engines.singbox.SingboxAdvancedSettingsScreen
import ru.ozero.app.ui.settings.engines.singbox.SingboxEngineSettingsViewModel
import ru.ozero.app.ui.settings.engines.singbox.SingboxSettingsUiState
import ru.ozero.app.ui.theme.OzeroTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h1300dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ExternalActionChoiceRecoveryTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun restoreDisablesDuplicateRequestsAndDismissedErrorIsConsumedBeforeRetry() {
        val flow = MutableStateFlow(SingboxSettingsUiState())
        val model = mockk<SingboxEngineSettingsViewModel>(relaxed = true)
        every { model.state } returns flow
        every { model.onRestoreDefaults() } answers {
            flow.value = flow.value.copy(isRestoringDefaults = true)
        }
        every { model.consumeRestoreError() } answers {
            flow.value = flow.value.copy(restoreError = null)
        }
        rule.setContent { OzeroTheme { SingboxAdvancedSettingsScreen(onBack = {}, viewModel = model) } }
        val restore = rule.onNodeWithTag("singbox_restore_defaults_button")
        val confirm = hasText(rule.activity.getString(R.string.singbox_restore_defaults_button)) and
            hasAnyAncestor(isDialog())
        restore.performScrollTo().performClick()
        rule.onNode(confirm).performClick()
        restore.assertIsNotEnabled()
        verify(exactly = 1) { model.onRestoreDefaults() }
        rule.runOnIdle { flow.value = flow.value.copy(isRestoringDefaults = false, restoreError = "storage busy") }
        val notice = rule.onNodeWithText("storage busy")
        notice.assertExists()
        verify(exactly = 0) { model.consumeRestoreError() }
        rule.mainClock.advanceTimeBy(6_000)
        notice.assertDoesNotExist()
        verify(exactly = 1) { model.consumeRestoreError() }
        restore.assertIsEnabled().performScrollTo().performClick()
        rule.onNode(confirm).performClick()
        restore.assertIsNotEnabled()
        rule.runOnIdle { flow.value = flow.value.copy(isRestoringDefaults = false) }
        restore.assertIsEnabled()
        notice.assertDoesNotExist()
        verify(exactly = 2) { model.onRestoreDefaults() }
    }
}
