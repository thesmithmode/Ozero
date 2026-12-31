package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.lifecycle.viewModelScope
import java.io.IOException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowToast
import ru.ozero.app.settings.SettingsRepositoryImpl
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.enginescore.settings.AutoStartGateway
import ru.ozero.enginescore.settings.SettingsKeys
import kotlin.test.assertEquals
import kotlin.test.assertNull

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w480dp-h1050dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ByeDpiEditorWriteFeedbackComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private var rejectNext = false
    private var commits = 0
    private val initial = preferencesOf(
        SettingsKeys.BYDPI_WINNING_ARGS to "old-editor-value",
        SettingsKeys.BYDPI_USE_UI_MODE to true,
        SettingsKeys.BYDPI_DEFAULT_ACCEPTED to false,
    )
    private val store = object : DataStore<Preferences> {
        override val data = MutableStateFlow(initial)
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
            val result = transform(data.value)
            if (rejectNext) {
                rejectNext = false
                throw IOException("fixture editor storage unavailable")
            }
            data.value = result
            commits++
            return result
        }
    }
    private val repository = SettingsRepositoryImpl(
        store,
        object : AutoStartGateway {
            override fun setAutoStart(enabled: Boolean) = error("Unexpected boot receiver update")
        },
    )
    private lateinit var viewModel: ByeDpiEngineSettingsViewModel

    @After
    fun release() {
        if (::viewModel.isInitialized) compose.runOnUiThread { viewModel.viewModelScope.cancel() }
    }

    @Test
    fun editorSaveAndResetRetainDraftOnFailureAndRetryWithoutNewFeedback() {
        viewModel = compose.runOnUiThread { ByeDpiEngineSettingsViewModel(repository) }
        compose.setContent { OzeroTheme { ByeDpiEngineSettingsScreen(onBack = {}, viewModel = viewModel) } }
        val mode = compose.onNodeWithTag("byedpi_mode_cmd_segment")
        mode.performScrollTo().performClick().assertIsSelected()
        val args = compose.onNodeWithTag("byedpi_args_field")
        args.performScrollTo().performTextReplacement("new-editor-value")
        val save = compose.onNodeWithTag("byedpi_save_btn").assertIsEnabled()
        val notices = ShadowToast.shownToastCount()

        compose.runOnIdle { rejectNext = true }
        save.performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(notices, ShadowToast.shownToastCount())
        assertEquals(initial, store.data.value)
        assertEquals(0, commits)
        args.assertTextContains("new-editor-value")
        mode.assertIsSelected()
        save.assertIsEnabled()

        save.performClick()
        save.assertIsNotEnabled()
        assertEquals("new-editor-value", store.data.value[SettingsKeys.BYDPI_WINNING_ARGS])
        assertEquals(false, store.data.value[SettingsKeys.BYDPI_USE_UI_MODE])
        assertEquals(1, commits)
        val saved = store.data.value
        val reset = compose.onNodeWithTag("byedpi_reset_btn").assertIsEnabled()
        compose.runOnIdle { rejectNext = true }
        reset.performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(notices, ShadowToast.shownToastCount())
        assertEquals(saved, store.data.value)
        assertEquals(1, commits)
        args.assertTextContains("new-editor-value")
        reset.assertIsEnabled()

        reset.performClick()
        reset.assertIsNotEnabled()
        assertNull(store.data.value[SettingsKeys.BYDPI_WINNING_ARGS])
        assertEquals(true, store.data.value[SettingsKeys.BYDPI_DEFAULT_ACCEPTED])
        assertEquals(false, store.data.value[SettingsKeys.BYDPI_USE_UI_MODE])
        assertEquals(2, commits)
        assertEquals(notices, ShadowToast.shownToastCount())
    }

}
