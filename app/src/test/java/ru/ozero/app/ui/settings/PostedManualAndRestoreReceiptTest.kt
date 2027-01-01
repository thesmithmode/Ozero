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
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.ozero.app.settings.SettingsRepositoryImpl
import ru.ozero.enginescore.settings.SettingsRepository
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class PostedManualAndRestoreReceiptTest {
    @Test
    fun manualReceiptAfterRestoreSampleButBeforeFrameworkUpdateCannotUndoRestore() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = PreferenceDataStoreFactory.create(scope = scope) { File(app.cacheDir, "both.preferences_pb") }
        val actual = SettingsRepositoryImpl(store, mockk())
        val previous = AppCompatDelegate.getApplicationLocales()
        try {
            LocaleApplier.select(actual, "en")
            val written = CompletableDeferred<Unit>()
            val returnManual = CompletableDeferred<Unit>()
            val returning = CompletableDeferred<Unit>()
            val sampled = CompletableDeferred<Unit>()
            val returnRestore = CompletableDeferred<Unit>()
            val delayed = object : SettingsRepository by actual {
                override suspend fun setUiLocaleTag(tag: String?) {
                    actual.setUiLocaleTag(tag)
                    written.complete(Unit)
                    returnManual.await()
                    returning.complete(Unit)
                }
            }
            val manual = launch(start = CoroutineStart.UNDISPATCHED) { LocaleApplier.select(delayed, "fr") }
            written.await()
            actual.setUiLocaleTag("ar")
            val restore = launch(start = CoroutineStart.UNDISPATCHED) {
                LocaleApplier.restore(app, "ar") {
                    val captured = actual.settings.first().uiLocaleTag
                    sampled.complete(Unit)
                    returnRestore.await()
                    captured
                }
            }
            sampled.await()
            returnManual.complete(Unit)
            returning.await()
            returnRestore.complete(Unit)
            joinAll(manual, restore)
            assertEquals("ar", actual.settings.first().uiLocaleTag)
            assertEquals("ar", AppCompatDelegate.getApplicationLocales().toLanguageTags())
        } finally {
            AppCompatDelegate.setApplicationLocales(previous)
            scope.cancel()
        }
    }
}
