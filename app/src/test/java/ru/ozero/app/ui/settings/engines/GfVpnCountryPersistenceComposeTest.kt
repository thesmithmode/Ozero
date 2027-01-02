package ru.ozero.app.ui.settings.engines

import android.app.Application
import android.os.Looper
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.plus
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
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
import ru.ozero.app.ui.RootNavigationScreensFixture
import ru.ozero.app.ui.back
import ru.ozero.app.ui.openExpertSettings
import ru.ozero.app.ui.openSettingsRow
import ru.ozero.commonvpn.TunnelController
import ru.ozero.corebackup.AppBackupData
import ru.ozero.corebackup.AppBackupManager
import ru.ozero.enginescore.PersistentLoggers
import ru.ozero.corebackup.BackupCategory
import ru.ozero.enginescore.settings.GfVpnOptions
import ru.ozero.enginescore.settings.GfVpnServerCatalog
import ru.ozero.enginescore.settings.SettingsKeys
import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "en-w480dp-h1050dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GfVpnCountryPersistenceComposeTest {
    private val fixture = RootNavigationScreensFixture()

    @get:Rule val rule = fixture.rule

    private val general = setOf(BackupCategory.GENERAL_SETTINGS)
    private val initial = GfVpnOptions(serverSelection = "JP", transport = "MK")
    private val restored = GfVpnOptions(
        serverSelection = "DE7", transport = "H2", simultaneousConnections = 3,
        maxConcurrentAttempts = 4, rotation = "true", autoUpdate = false,
        cachedNodes = false, bypassLocalServices = true,
    )

    @Test
    fun restoredCountryDismissesThePreviousMenuAndFreshSelectionSurvivesReopening() {
        val journey = journey()
        try {
            val (manager, backup) = archive(journey)
            openCountrySettings(journey, initial)
            openJapanMenu()
            val import = journey.scope.async { manager.import(backup, general) }
            waitFor { import.isCompleted && journey.model.settings.value.gfVpnOptions == restored }
            runBlocking { import.await() }
            rule.onNodeWithText("JP15").assertDoesNotExist()
            text(R.string.gfvpn_any_server).assertDoesNotExist()
            country("DE").assertIsSelected()
            rule.onNodeWithText("DE7").performScrollTo().assertExists()
            rule.onAllNodesWithText("DE7").assertCountEquals(1)

            country("JP").performClick()
            waitFor { journey.model.settings.value.gfVpnOptions == restored.copy(serverSelection = "JP") }
            text(R.string.gfvpn_any_server).performScrollTo().performClick()
            rule.onNodeWithText("JP15").performClick()
            reopenAndCheckJapan(journey, restored.copy(serverSelection = "JP15"))
        } finally {
            journey.close()
        }
    }

    @Test
    fun choosingANamedServerDuringRestorePreservesTheOtherRestoredPreferences() {
        val journey = journey()
        try {
            val (manager, backup) = archive(journey)
            openCountrySettings(journey, initial)
            openJapanMenu()
            journey.store.hold.set(true)
            val import = journey.scope.async { manager.import(backup, general) }
            waitFor { journey.store.admitted.isCompleted }
            val submitted = journey.store.submitted.get()
            rule.onNodeWithText("JP15").performClick()
            waitFor { journey.store.submitted.get() > submitted }
            journey.store.release.complete(Unit)
            waitFor { import.isCompleted && journey.store.completed.get() == journey.store.submitted.get() }
            runBlocking { import.await() }
            val chosen = restored.copy(serverSelection = "JP15")
            assertStored(journey, chosen)
            reopenAndCheckJapan(journey, chosen)
        } finally {
            journey.close()
        }
    }

    @Test
    fun rejectedServerChoiceDoesNotEscapeTheUiCoroutineAndAnExplicitRetrySavesIt() {
        val previous = GfVpnOptions(serverSelection = "JP", transport = "H2", autoUpdate = false)
        val journey = journey(previous)
        val model = journey.model
        val uncaught = Collections.synchronizedList(mutableListOf<Throwable>())
        val originalScope = model.viewModelScope
        val observedScope = originalScope + CoroutineExceptionHandler { _, failure -> uncaught += failure }
        try {
            openCountrySettings(journey, previous)
            openJapanMenu()
            mockkStatic(ViewModel::viewModelScope)
            mockkObject(PersistentLoggers)
            every { model.viewModelScope } returns observedScope
            every { PersistentLoggers.warn(any(), any(), any()) } returns Unit
            val existing = originalScope.coroutineContext.job.children.toSet()
            journey.store.rejected.set(IOException("fixture write failure"))
            rule.onNodeWithText("JP15").performClick()
            waitFor {
                journey.store.rejected.get() == null &&
                    (originalScope.coroutineContext.job.children.toSet() - existing).isEmpty()
            }
            assertStored(journey, previous)
            text(R.string.gfvpn_any_server).performScrollTo().assertExists()
            assertEquals(emptyList<Throwable>(), uncaught.toList())

            text(R.string.gfvpn_any_server).performClick()
            rule.onNodeWithText("JP15").performClick()
            assertJapanChoice(journey, previous.copy(serverSelection = "JP15"))
            assertEquals(emptyList<Throwable>(), uncaught.toList())
            verify(exactly = 1) { PersistentLoggers.warn("GfVpnSettingsViewModel", "settings write failed", null) }
        } finally {
            unmockkStatic(ViewModel::viewModelScope)
            unmockkObject(PersistentLoggers)
            journey.close()
        }
    }

    private fun assertJapanChoice(journey: Journey, expected: GfVpnOptions) {
        waitFor { journey.model.settings.value.gfVpnOptions == expected }
        assertStored(journey, expected)
        country("JP").assertIsSelected()
        rule.onNodeWithText("JP15").performScrollTo().assertExists()
    }

    private fun reopenAndCheckJapan(journey: Journey, expected: GfVpnOptions) {
        assertJapanChoice(journey, expected)
        fixture.back()
        fixture.openSettingsRow("settings_gfvpn_row")
        assertJapanChoice(journey, expected)
    }

    private fun openJapanMenu() {
        country("JP").assertIsSelected()
        text(R.string.gfvpn_any_server).performScrollTo().performClick()
        rule.onNodeWithText("JP15").assertExists()
    }

    private fun country(code: String): SemanticsNodeInteraction {
        val item = GfVpnServerCatalog.countries.getValue(code)
        val iso = code.take(2)
        val flag = iso.map { String(Character.toChars(0x1F1E6 + it.code - 'A'.code)) }.joinToString("")
        val name = Locale.Builder().setRegion(iso).build().displayCountry
        val label = rule.activity.getString(R.string.gfvpn_country_entry, flag, name, item.size)
        fixture.scroll(hasText(label))
        return rule.onNodeWithText(label).performScrollTo()
    }

    private fun text(id: Int) = rule.onNodeWithText(rule.activity.getString(id))

    private fun assertStored(journey: Journey, expected: GfVpnOptions) {
        assertEquals(expected.encode(), runBlocking { journey.store.data.first()[SettingsKeys.GFVPN_OPTIONS] })
    }

    private fun journey(seed: GfVpnOptions? = null): Journey {
        val activity = rule.activity
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        return try {
            val store = HeldStore(
                PreferenceDataStoreFactory.create(scope = scope) {
                    File(activity.cacheDir, "gfvpn-choice.preferences_pb")
                }
            )
            val repository = SettingsRepositoryImpl(store, mockk())
            seed?.let { options ->
                runBlocking {
                    repository.updateGfVpnOptions { options }
                    assertEquals(options.encode(), store.data.first()[SettingsKeys.GFVPN_OPTIONS])
                }
            }
            val model = rule.runOnIdle { GfVpnSettingsViewModel(repository, TunnelController()) }
            Journey(scope, repository, store, model)
        } catch (failure: Throwable) {
            scope.cancel()
            throw failure
        }
    }

    private fun archive(journey: Journey): Pair<AppBackupManager, AppBackupData> {
        val manager = BackupModule.provideAppBackupManager(
            rule.activity.applicationContext, journey.store, mockk(), mockk(), mockk(), mockk(relaxed = true),
            mockk(), mockk(), mockk(), mockk(), mockk(),
        )
        val backup = runBlocking {
            journey.repository.updateGfVpnOptions { restored }
            manager.export(general)
        }
        return manager to backup
    }

    private fun openCountrySettings(journey: Journey, options: GfVpnOptions) {
        runBlocking {
            if (journey.store.data.first()[SettingsKeys.GFVPN_OPTIONS] != options.encode()) {
                journey.repository.updateGfVpnOptions { options }
            }
        }
        assertStored(journey, options)
        waitFor { journey.model.settings.value.gfVpnOptions == options && journey.model.editable.value }
        fixture.register(journey.model)
        fixture.openExpertSettings()
        fixture.openSettingsRow("settings_gfvpn_row")
    }

    private class Journey(
        val scope: CoroutineScope,
        val repository: SettingsRepositoryImpl,
        val store: HeldStore,
        val model: GfVpnSettingsViewModel,
    ) {
        fun close() {
            store.release.complete(Unit)
            model.viewModelScope.cancel()
            scope.cancel()
        }
    }

    private class HeldStore(private val actual: DataStore<Preferences>) : DataStore<Preferences> by actual {
        val hold = AtomicBoolean()
        val rejected = AtomicReference<IOException?>()
        val admitted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val submitted = AtomicInteger()
        val completed = AtomicInteger()

        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
            submitted.incrementAndGet()
            return try {
                actual.updateData { current ->
                    val result = transform(current)
                    if (hold.getAndSet(false)) {
                        admitted.complete(Unit)
                        release.await()
                    }
                    rejected.getAndSet(null)?.let { throw it }
                    result
                }
            } finally {
                completed.incrementAndGet()
            }
        }
    }

    private fun waitFor(condition: () -> Boolean) = rule.waitUntil(8_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }
}
