package ru.ozero.app.ui.backup

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.StateRestorationTester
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.corebackup.AppBackupManager
import ru.ozero.corebackup.BackupCategory
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "en-rUS-w480dp-h1050dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BackupDocumentHostComposeTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val manager = mockk<AppBackupManager>(relaxed = true)
    private val models = mutableListOf<BackupViewModel>()
    private lateinit var active: MutableState<BackupViewModel>
    private val model get() = active.value
    private val visible = mutableStateOf(true)
    private val launches = mutableListOf<Pair<Int, Intent>>()
    private val picker = object : ActivityResultRegistryOwner {
        override val activityResultRegistry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?,
            ) {
                launches += requestCode to contract.createIntent(rule.activity, input)
            }
        }
    }

    private fun newModel() = BackupViewModel(manager, Dispatchers.Main.immediate).also(models::add)

    private fun render(): StateRestorationTester {
        active = rule.runOnUiThread { mutableStateOf(newModel()) }
        return StateRestorationTester(rule).also { restoration ->
            restoration.setContent {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker) {
                    OzeroTheme { if (visible.value) BackupScreen(onBack = {}, viewModel = model) }
                }
            }
        }
    }

    private fun openImport() = rule.onNodeWithText(rule.activity.getString(R.string.backup_import_button))
        .assertIsEnabled().performClick()

    private fun finish(index: Int, uri: Uri?) {
        rule.runOnIdle {
            val result = if (uri == null) Activity.RESULT_CANCELED else Activity.RESULT_OK
            val returned = Intent().setData(uri)
            assertTrue(picker.activityResultRegistry.dispatchResult(launches[index].first, result, returned))
        }
        rule.waitForIdle()
    }

    private fun file(name: String, locale: String): Uri {
        val file = File(rule.activity.cacheDir, name)
        file.writeText("""{"version":3,"settings":{"uiLocaleTag":"$locale"}}""")
        return Uri.fromFile(file)
    }

    private fun confirmCurrentImport(uri: Uri, index: Int) {
        finish(index, uri)
        rule.runOnIdle { assertNotNull(model.preview.value) }
        rule.onNodeWithTag(BackupTestTags.CATEGORY_CONFIRM).assertIsEnabled().performClick()
        rule.runOnIdle { assertEquals(BackupUiState.ImportSuccess, model.uiState.value) }
    }

    @After
    fun release() {
        models.forEach { it.viewModelScope.cancel() }
    }

    @Test
    fun returningToBackupRecoversACancelledPickerAndRejectsAnOlderDocument() {
        render()
        openImport()
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, launches.single().second.action)
        rule.runOnIdle { visible.value = false }
        rule.waitForIdle()
        finish(0, null)
        rule.runOnIdle { visible.value = true }
        openImport()
        assertEquals(2, launches.size)
        rule.runOnIdle { visible.value = false }
        rule.waitForIdle()
        rule.runOnIdle { visible.value = true }
        openImport()
        assertEquals(3, launches.size)
        finish(1, file("discarded-backup.json", "en"))
        rule.runOnIdle { assertNull(model.preview.value) }
        coVerify(exactly = 0) { manager.import(any(), any()) }
        confirmCurrentImport(file("new-backup.json", "fr"), 2)
        coVerify(exactly = 1) {
            manager.import(match { it.settings.uiLocaleTag == "fr" }, setOf(BackupCategory.GENERAL_SETTINGS))
        }
        coVerify(exactly = 0) { manager.export(any()) }
    }

    @Test
    fun changingTheBackupOwnerDoesNotAuthorizeThePreviousOwnersDocument() {
        render()
        openImport()
        rule.runOnIdle { active.value = newModel() }
        openImport()
        assertEquals(2, launches.size)
        finish(0, file("previous-owner.json", "en"))
        rule.runOnIdle { assertNull(model.preview.value) }
        confirmCurrentImport(file("current-owner.json", "ru"), 1)
        coVerify(exactly = 0) { manager.import(match { it.settings.uiLocaleTag == "en" }, any()) }
        coVerify(exactly = 1) {
            manager.import(match { it.settings.uiLocaleTag == "ru" }, setOf(BackupCategory.GENERAL_SETTINGS))
        }
    }

    @Test
    fun anOpenImportSurvivesSavedStateRecreationAndOnlyUsesTheReturnedDocument() {
        val restoration = render()
        openImport()
        restoration.emulateSavedInstanceStateRestore()
        rule.runOnIdle { assertNull(model.preview.value) }
        confirmCurrentImport(file("restored-backup.json", "de"), 0)
        assertEquals(1, launches.size)
        coVerify(exactly = 1) {
            manager.import(match { it.settings.uiLocaleTag == "de" }, setOf(BackupCategory.GENERAL_SETTINGS))
        }
    }
}
