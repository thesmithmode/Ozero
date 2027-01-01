package ru.ozero.app.ui.settings

import android.app.Application
import android.app.LocaleManager
import android.os.LocaleList
import androidx.appcompat.app.AppCompatDelegate
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.test.core.app.ApplicationProvider
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.ozero.app.settings.SettingsRepositoryImpl
import ru.ozero.enginescore.settings.SettingsKeys
import ru.ozero.enginescore.settings.SettingsModel
import java.io.File
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class RestoredAppLocaleTest {
    @Test
    @Config(sdk = [28])
    fun legacyAndroidRestoresOneSupportedChoiceWithoutApplyingUnknownBackupValues() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val previous = AppCompatDelegate.getApplicationLocales()
        try {
            LocaleApplier.restore(app, "ar") { "ar" }
            assertEquals("ar", AppCompatDelegate.getApplicationLocales().toLanguageTags())
            LocaleApplier.restore(app, "en,fr") { error("unsupported selection") }
            assertEquals("ar", AppCompatDelegate.getApplicationLocales().toLanguageTags())
        } finally {
            AppCompatDelegate.setApplicationLocales(previous)
        }
    }

    @Test
    @Config(sdk = [34])
    fun blankAndUnknownBackupValuesLeaveTheSystemSelectionAlone() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val platform = app.getSystemService(LocaleManager::class.java)
        val previous = platform.applicationLocales
        try {
            platform.applicationLocales = LocaleList.getEmptyLocaleList()
            LocaleApplier.restore(app, "zz") { error("unsupported selection") }
            LocaleApplier.restore(app, " ") { error("absent selection") }
            assertEquals("", platform.applicationLocales.toLanguageTags())
        } finally {
            platform.applicationLocales = previous
        }
    }

    @Test
    @Config(sdk = [28])
    fun cancelledAndFailedRestoresReleaseTheNextLanguageSelection() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val previous = AppCompatDelegate.getApplicationLocales()
        try {
            LocaleApplier.apply("en")
            val cancelled = launch(start = CoroutineStart.UNDISPATCHED) {
                LocaleApplier.restore(app, "ar") { awaitCancellation() }
            }
            cancelled.cancelAndJoin()
            val failure = IOException("settings read failed")
            val result = runCatching { LocaleApplier.restore(app, "ar") { throw failure } }
            assertEquals(failure, result.exceptionOrNull())
            assertEquals("en", AppCompatDelegate.getApplicationLocales().toLanguageTags())
            LocaleApplier.restore(app, "de") { "de" }
            assertEquals("de", AppCompatDelegate.getApplicationLocales().toLanguageTags())
        } finally {
            AppCompatDelegate.setApplicationLocales(previous)
        }
    }

    @Test
    @Config(sdk = [28])
    fun newerManualSelectionWinsWhenTheDataStoreSnapshotReturnsLate() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val previous = AppCompatDelegate.getApplicationLocales()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = PreferenceDataStoreFactory.create(scope = scope) { File(app.cacheDir, "late.preferences_pb") }
        try {
            store.edit { it[SettingsKeys.UI_LOCALE_TAG] = "ar" }
            LocaleApplier.apply("en")
            val sampled = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val restore = launch(start = CoroutineStart.UNDISPATCHED) {
                LocaleApplier.restore(app, "ar") {
                    val snapshot = store.data.first()[SettingsKeys.UI_LOCALE_TAG]
                    sampled.complete(Unit)
                    release.await()
                    snapshot
                }
            }
            sampled.await()
            val repo = SettingsRepositoryImpl(store, mockk())
            val committed = CompletableDeferred<SettingsModel>()
            val later = returningLocaleSettings(repo, committed)
            val manual = launch(start = CoroutineStart.UNDISPATCHED) { LocaleApplier.select(later, "fr") }
            committed.await()
            release.complete(Unit)
            joinAll(restore, manual)
            assertEquals("fr", AppCompatDelegate.getApplicationLocales().toLanguageTags())
            LocaleApplier.restore(app, "ar") { store.data.first()[SettingsKeys.UI_LOCALE_TAG] }
            assertEquals("fr", AppCompatDelegate.getApplicationLocales().toLanguageTags())
        } finally {
            AppCompatDelegate.setApplicationLocales(previous)
            scope.cancel()
        }
    }
}
