package ru.ozero.app.ui.settings

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.lifecycle.viewModelScope
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.di.BackupModule
import ru.ozero.app.settings.SettingsRepositoryImpl
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.corebackup.BackupCategory
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.SettingsKeys
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "en-w480dp-h1050dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AutoPriorityRestoreComposeTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun movingOneEngineDuringRestoreDoesNotReplaceTheRestoredOrderOfOtherEngines() {
        val activity = rule.activity
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val actual = PreferenceDataStoreFactory.create(scope = scope) {
            File(activity.cacheDir, "restore-priority.preferences_pb")
        }
        val store = HeldWrites(actual)
        val repository = SettingsRepositoryImpl(store, mockk())
        val manager = BackupModule.provideAppBackupManager(
            activity.applicationContext, store, mockk(), mockk(), mockk(), mockk(relaxed = true),
            mockk(), mockk(), mockk(), mockk(), mockk(),
        )
        val general = setOf(BackupCategory.GENERAL_SETTINGS)
        val before = listOf(
            EngineId.WARP, EngineId.BYEDPI, EngineId.URNETWORK, EngineId.SINGBOX,
            EngineId.GFVPN, EngineId.FPTN, EngineId.MASQUE,
        )
        val restored = listOf(
            EngineId.GFVPN, EngineId.BYEDPI, EngineId.WARP, EngineId.URNETWORK,
            EngineId.SINGBOX, EngineId.FPTN, EngineId.MASQUE,
        )
        val backup = runBlocking {
            repository.setEngineAutoPriority(restored)
            manager.export(general).also { repository.setEngineAutoPriority(before) }
        }
        val model = SettingsViewModel(repository)
        try {
            rule.setContent {
                var autoMode by remember { mutableStateOf(false) }
                OzeroTheme {
                    if (autoMode) {
                        AutoModeSettingsScreen(onBack = { autoMode = false }, viewModel = model)
                    } else {
                        SettingsScreen(
                            onBack = {}, onOpenAllowedApps = {}, onOpenServers = {},
                            onOpenAutoModeSettings = { autoMode = true }, viewModel = model,
                        )
                    }
                }
            }
            store.hold.set(true)
            val restore = scope.async { manager.import(backup, general) }
            waitFor { store.admitted.isCompleted }
            openAutoMode()
            rule.onNodeWithText("1. " + EngineId.WARP.displayName).assertExists()
            rule.onNodeWithText("2. " + EngineId.BYEDPI.displayName).assertExists()
            val submitted = store.submitted.get()
            rule.onNodeWithTag(SettingsTestTags.AUTO_PRIORITY_UP_PREFIX + EngineId.BYEDPI.name).performClick()
            waitFor { store.submitted.get() > submitted }
            store.release.complete(Unit)
            waitFor { restore.isCompleted && store.completed.get() == store.submitted.get() }
            runBlocking { restore.await() }
            assertEquals(restored, runBlocking { repository.settings.first().engineAutoPriority })
            assertEquals(
                restored.joinToString(",") { it.name },
                runBlocking { actual.data.first()[SettingsKeys.ENGINE_AUTO_PRIORITY] },
            )

            waitFor { rule.onAllNodesWithText("1. " + EngineId.GFVPN.displayName).fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithTag(SettingsTestTags.AUTO_PRIORITY_UP_PREFIX + EngineId.BYEDPI.name).performClick()
            val after = listOf(EngineId.BYEDPI, EngineId.GFVPN) + restored.drop(2)
            waitFor { (model.uiState.value as? SettingsUiState.Content)?.model?.engineAutoPriority == after }
            assertEquals(
                after.joinToString(",") { it.name },
                runBlocking { actual.data.first()[SettingsKeys.ENGINE_AUTO_PRIORITY] },
            )
            rule.onNodeWithContentDescription(activity.getString(ru.ozero.app.R.string.settings_back)).performClick()
            openAutoMode()
            rule.onNodeWithText("1. " + EngineId.BYEDPI.displayName).assertExists()
            rule.onNodeWithText("2. " + EngineId.GFVPN.displayName).assertExists()
        } finally {
            store.release.complete(Unit)
            model.viewModelScope.cancel()
            scope.cancel()
        }
    }

    private class HeldWrites(private val actual: DataStore<Preferences>) : DataStore<Preferences> by actual {
        val hold = AtomicBoolean()
        val admitted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val submitted = AtomicInteger()
        val completed = AtomicInteger()

        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
            submitted.incrementAndGet()
            return try {
                actual.updateData { current ->
                    val next = transform(current)
                    if (hold.getAndSet(false)) {
                        admitted.complete(Unit)
                        release.await()
                    }
                    next
                }
            } finally {
                completed.incrementAndGet()
            }
        }
    }

    private fun openAutoMode() {
        val target = SettingsTestTags.AUTO_MODE_OPEN_ROW
        rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex))
            .performScrollToNode(hasTestTag(target))
        rule.onNodeWithTag(target).performClick()
    }

    private fun waitFor(condition: () -> Boolean) = rule.waitUntil(8_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }
}
