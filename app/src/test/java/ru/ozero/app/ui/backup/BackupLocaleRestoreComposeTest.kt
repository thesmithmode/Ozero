package ru.ozero.app.ui.backup

import android.app.Activity
import android.app.Application
import android.app.LocaleManager
import android.content.Intent
import android.net.Uri
import android.os.LocaleList
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.core.app.ActivityOptionsCompat
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.di.BackupModule
import ru.ozero.app.settings.SettingsRepositoryImpl
import ru.ozero.app.ui.settings.SettingsScreen
import ru.ozero.app.ui.settings.SettingsTestTags
import ru.ozero.app.ui.settings.SettingsViewModel
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.corebackup.AppBackupSerializer
import ru.ozero.corebackup.BackupCategory
import java.io.ByteArrayInputStream
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "en-w480dp-h1050dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BackupLocaleRestoreComposeTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun returningFromBackupShowsTheRestoredLanguageOnlyWhenGeneralSettingsWereConfirmed() {
        val activity = rule.activity
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = PreferenceDataStoreFactory.create(scope = scope) {
            File(activity.cacheDir, "locale.preferences_pb")
        }
        val settings = SettingsRepositoryImpl(store, mockk())
        val manager = BackupModule.provideAppBackupManager(
            activity.applicationContext, store, mockk(), mockk(), mockk(), mockk(relaxed = true),
            mockk(), mockk(), mockk(), mockk(), mockk(),
        )
        val platform = activity.getSystemService(LocaleManager::class.java)
        val previous = platform.applicationLocales
        try {
            val payload = runBlocking {
                settings.setUiLocaleTag("ar")
                settings.setCustomDnsServers(listOf("192.0.2.1"))
                val exported = manager.export(setOf(BackupCategory.GENERAL_SETTINGS, BackupCategory.DNS_HOSTS))
                settings.setUiLocaleTag("en")
                AppBackupSerializer.serialize(exported)
            }
            platform.applicationLocales = LocaleList.forLanguageTags("en")
            val uri = Uri.parse("content://backup.fixture/settings.json")
            shadowOf(activity.contentResolver).registerInputStreamSupplier(uri) {
                ByteArrayInputStream(payload.toByteArray())
            }
            val backup = BackupViewModel(manager)
            val settingsModel = SettingsViewModel(settings)
            val picker = pickerFor(uri)
            rule.setContent {
                var detail by remember { mutableStateOf(false) }
                OzeroTheme {
                    if (detail) {
                        CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker) {
                            BackupScreen(onBack = { detail = false }, viewModel = backup)
                        }
                    } else {
                        SettingsScreen(
                            onBack = {}, onOpenAllowedApps = {}, onOpenServers = {},
                            onOpenBackup = { detail = true }, viewModel = settingsModel,
                        )
                    }
                }
            }

            for ((includeGeneral, expected) in listOf(false to "en", true to "ar")) {
                scrollToRow("settings_backup_row").performClick()
                rule.onNodeWithText(activity.getString(R.string.backup_import_button)).performClick()
                waitFor { backup.preview.value != null }
                val excluded = if (includeGeneral) BackupCategory.DNS_HOSTS else BackupCategory.GENERAL_SETTINGS
                rule.onNodeWithTag(BackupTestTags.CATEGORY_CHECKBOX_PREFIX + excluded.name)
                    .performScrollTo().performClick()
                rule.onNodeWithTag(BackupTestTags.CATEGORY_CONFIRM).performClick()
                waitFor { backup.receipt.value?.state == BackupUiState.ImportSuccess }
                rule.onNodeWithContentDescription(activity.getString(R.string.settings_back)).performClick()
                val label = if (includeGeneral) R.string.settings_language_ar else R.string.settings_language_en
                scrollToRow(SettingsTestTags.LANGUAGE_ROW).assertTextContains(activity.getString(label))
                assertEquals(expected, runBlocking { settings.settings.first().uiLocaleTag })
                assertEquals(expected, platform.applicationLocales.toLanguageTags())
                rule.runOnIdle { backup.dismissResult() }
            }
        } finally {
            platform.applicationLocales = previous
            scope.cancel()
        }
    }

    private fun scrollToRow(tag: String) = rule.onNodeWithTag(tag).also {
        rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)).performScrollToNode(hasTestTag(tag))
    }

    private fun waitFor(condition: () -> Boolean) = rule.waitUntil(8_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    private fun pickerFor(uri: Uri): ActivityResultRegistryOwner = object : ActivityResultRegistryOwner {
        override val activityResultRegistry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?,
            ) {
                assertEquals(Intent.ACTION_OPEN_DOCUMENT, contract.createIntent(rule.activity, input).action)
                assertTrue(dispatchResult(requestCode, Activity.RESULT_OK, Intent().setData(uri)))
            }
        }
    }
}
