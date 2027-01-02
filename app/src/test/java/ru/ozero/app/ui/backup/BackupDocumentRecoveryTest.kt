package ru.ozero.app.ui.backup

import android.app.Activity
import android.app.Application
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.viewModelScope
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.ozero.app.R
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.corebackup.AppBackupManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w480dp-h1050dp-mdpi")
class BackupDocumentRecoveryTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val manager = mockk<AppBackupManager>(relaxed = true)
    private lateinit var model: BackupViewModel
    private var requestCode: Int? = null
    private val launches = mutableListOf<String?>()
    private val picker = object : ActivityResultRegistryOwner {
        override val activityResultRegistry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?,
            ) {
                check(this@BackupDocumentRecoveryTest.requestCode == null)
                this@BackupDocumentRecoveryTest.requestCode = requestCode
                launches += contract.createIntent(rule.activity, input).action
            }
        }
    }

    @After
    fun release() {
        if (::model.isInitialized) model.viewModelScope.cancel()
    }

    private fun text(id: Int) = rule.onNodeWithText(rule.activity.getString(id))

    private fun render(version: androidx.compose.runtime.State<Int> = mutableStateOf(0)) {
        model = rule.runOnUiThread { BackupViewModel(manager, Dispatchers.Main.immediate) }
        rule.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker) {
                OzeroTheme {
                    BackupScreen(onBack = {}, viewModel = model, showWarning = version.value % 2 == 0)
                }
            }
        }
    }

    private fun cancelDocument() {
        rule.runOnIdle {
            val code = checkNotNull(requestCode)
            requestCode = null
            assertTrue(picker.activityResultRegistry.dispatchResult(code, Activity.RESULT_CANCELED, null))
        }
        rule.waitForIdle()
    }

    @Test
    fun outstandingImportRejectsBothActionsUntilCancellation() {
        render()
        text(R.string.backup_import_button).performClick()
        text(R.string.backup_import_button).performClick()
        text(R.string.backup_export_button).performClick()
        rule.onNodeWithTag(BackupTestTags.CATEGORY_CONFIRM).performClick()
        rule.runOnIdle { assertEquals(listOf(Intent.ACTION_OPEN_DOCUMENT), launches) }

        cancelDocument()
        text(R.string.backup_export_button).performClick()
        rule.onNodeWithTag(BackupTestTags.CATEGORY_CONFIRM).performClick()
        rule.runOnIdle {
            assertEquals(listOf(Intent.ACTION_OPEN_DOCUMENT, Intent.ACTION_CREATE_DOCUMENT), launches)
        }
        cancelDocument()
        coVerify(exactly = 0) { manager.import(any(), any()) }
        coVerify(exactly = 0) { manager.export(any()) }
    }

    @Test
    fun recompositionDoesNotRelaunchAnOutstandingExport() {
        val version = mutableStateOf(0)
        render(version)
        text(R.string.backup_export_button).performClick()
        rule.onNodeWithTag(BackupTestTags.CATEGORY_CONFIRM).performClick()
        rule.runOnIdle { version.value++ }
        rule.waitForIdle()
        rule.runOnIdle { assertEquals(listOf(Intent.ACTION_CREATE_DOCUMENT), launches) }

        cancelDocument()
        text(R.string.backup_import_button).performClick()
        rule.runOnIdle {
            assertEquals(listOf(Intent.ACTION_CREATE_DOCUMENT, Intent.ACTION_OPEN_DOCUMENT), launches)
        }
        cancelDocument()
        coVerify(exactly = 0) { manager.export(any()) }
        coVerify(exactly = 0) { manager.import(any(), any()) }
    }
}
