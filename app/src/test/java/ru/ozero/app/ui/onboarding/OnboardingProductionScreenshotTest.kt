package ru.ozero.app.ui.onboarding

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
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
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.backup.BackupUiState
import ru.ozero.app.ui.backup.BackupViewModel
import ru.ozero.app.ui.saveComparisonScreenshot
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.corebackup.AppBackupManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "ru-rRU-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OnboardingProductionScreenshotTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private lateinit var model: BackupViewModel
    private var request: Pair<Int, Intent>? = null
    private val owner = object : ViewModelStoreOwner {
        override val viewModelStore = ViewModelStore()
    }
    private val picker = object : ActivityResultRegistryOwner {
        override val activityResultRegistry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?,
            ) {
                request = requestCode to contract.createIntent(rule.activity, input)
            }
        }
    }

    @After
    fun release() {
        if (::model.isInitialized) model.viewModelScope.cancel()
    }

    @Test
    fun productionAdapterOpensAndCancelsImportAt360() {
        model = rule.runOnUiThread {
            BackupViewModel(mockk<AppBackupManager>(relaxed = true), Dispatchers.Main.immediate)
        }
        rule.runOnUiThread {
            val factory = object : ViewModelProvider.Factory {
                override fun <T : ViewModel> create(modelClass: Class<T>): T = requireNotNull(modelClass.cast(model))
            }
            ViewModelProvider(owner, factory)[BackupViewModel::class.java]
        }
        val page = mutableIntStateOf(0)
        lateinit var view: View
        rule.setContent {
            view = LocalView.current
            CompositionLocalProvider(
                LocalActivityResultRegistryOwner provides picker,
                LocalViewModelStoreOwner provides owner,
            ) {
                OzeroTheme {
                    Box(Modifier.size(360.dp, 640.dp).testTag("onboarding-viewport")) {
                        OnboardingContent(page.intValue, null, {}, { page.intValue++ }, {}, {})
                    }
                }
            }
        }
        val bounds = rule.onNodeWithTag("onboarding-viewport").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        rule.runOnIdle { saveComparisonScreenshot(view, bounds, "onboarding-language-360x640.png") }
        repeat(2) { rule.onNodeWithTag("onboarding_next").performClick() }
        rule.onNodeWithText(rule.activity.getString(R.string.onboarding_title_2)).assertIsDisplayed()
        rule.onNodeWithText(rule.activity.getString(R.string.backup_warning)).assertDoesNotExist()
        rule.onNodeWithText(rule.activity.getString(R.string.backup_export_button)).assertDoesNotExist()
        rule.runOnIdle { saveComparisonScreenshot(view, bounds, "onboarding-backup-360x640.png") }
        rule.onNodeWithText(rule.activity.getString(R.string.backup_import_button)).performClick()
        rule.runOnIdle {
            val (code, intent) = checkNotNull(request)
            assertEquals(Intent.ACTION_OPEN_DOCUMENT, intent.action)
            assertTrue(picker.activityResultRegistry.dispatchResult(code, Activity.RESULT_CANCELED, null))
        }
        rule.waitForIdle()
        assertEquals(BackupUiState.Idle, model.uiState.value)
        rule.onNodeWithTag("onboarding_next").performClick()
        rule.onNodeWithTag("onboarding_finish").assertIsDisplayed()
    }
}
