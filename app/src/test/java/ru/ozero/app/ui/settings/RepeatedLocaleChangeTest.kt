package ru.ozero.app.ui.settings

import android.app.Application
import androidx.appcompat.app.AppCompatDelegate
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.ozero.app.settings.SettingsRepositoryImpl
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SettingsRepository
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class RepeatedLocaleChangeTest {
    @Test
    fun delayedManualReconciliationCannotReapplyItsSnapshotAfterAThirdSelection() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = PreferenceDataStoreFactory.create(scope = scope) { File(app.cacheDir, "three.preferences_pb") }
        val repo = SettingsRepositoryImpl(store, mockk())
        val previous = AppCompatDelegate.getApplicationLocales()
        try {
            LocaleApplier.select(repo, "en")
            val admitted = CompletableDeferred<Unit>()
            val write = CompletableDeferred<Unit>()
            val sampled = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val delayed = object : SettingsRepository by repo {
                override suspend fun setUiLocaleTag(tag: String?) {
                    admitted.complete(Unit)
                    write.await()
                    repo.setUiLocaleTag(tag)
                }
                override val settings = flow {
                    val snapshot = repo.settings.first()
                    sampled.complete(Unit)
                    release.await()
                    emit(snapshot)
                }
            }
            val first = launch(start = CoroutineStart.UNDISPATCHED) { LocaleApplier.select(delayed, "fr") }
            admitted.await()
            repo.setUiLocaleTag("ar")
            LocaleApplier.restore(app, "ar") { repo.settings.first().uiLocaleTag }
            write.complete(Unit)
            sampled.await()
            val committed = CompletableDeferred<SettingsModel>()
            val systemSettings = returningLocaleSettings(repo, committed)
            val system = launch(start = CoroutineStart.UNDISPATCHED) { LocaleApplier.select(systemSettings, null) }
            committed.await()
            release.complete(Unit)
            joinAll(first, system)
            assertEquals(null, repo.settings.first().uiLocaleTag)
            assertEquals("", AppCompatDelegate.getApplicationLocales().toLanguageTags())
        } finally {
            AppCompatDelegate.setApplicationLocales(previous)
            scope.cancel()
        }
    }
}

internal fun returningLocaleSettings(repo: SettingsRepository, committed: CompletableDeferred<SettingsModel>) =
    object : SettingsRepository by repo {
        override suspend fun setUiLocaleTag(tag: String?) {
            repo.setUiLocaleTag(tag)
            committed.complete(repo.settings.first())
        }

        override val settings = flow { emit(committed.await()) }
    }
