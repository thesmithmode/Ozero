package ru.ozero.app.ui.settings

import android.app.Application
import androidx.appcompat.app.AppCompatDelegate
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.ozero.app.di.BackupModule
import ru.ozero.app.settings.SettingsRepositoryImpl
import ru.ozero.app.ui.onboarding.OnboardingViewModel
import ru.ozero.corebackup.BackupCategory
import ru.ozero.enginescore.PersistentLoggers
import ru.ozero.enginescore.settings.SettingsRepository
import java.io.File
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class DelayedManualLocaleReceiptTest {
    private enum class Write {
        BEFORE_RESTORE,
        AFTER_RESTORE,
        FAILED_REREAD,
        RECOVERED_REREAD,
        SUPERSEDED_REREAD,
        CANCELLED_REREAD,
    }

    private class DelayedSettings(
        private val delegate: SettingsRepository,
        private val ordering: Write,
    ) : SettingsRepository by delegate {
        val admitted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        var receiptReads = 0
            private set

        override val settings = when (ordering) {
            Write.FAILED_REREAD, Write.RECOVERED_REREAD, Write.SUPERSEDED_REREAD, Write.CANCELLED_REREAD -> flow {
                receiptReads++
                if (ordering == Write.CANCELLED_REREAD) throw CancellationException()
                if (ordering == Write.FAILED_REREAD || receiptReads == 1) {
                    if (ordering == Write.SUPERSEDED_REREAD) delegate.setUiLocaleTag("ar")
                    throw IOException("locale receipt read failed")
                }
                emitAll(delegate.settings)
            }
            else -> delegate.settings
        }

        override suspend fun setUiLocaleTag(tag: String?) {
            if (ordering == Write.BEFORE_RESTORE) delegate.setUiLocaleTag(tag)
            admitted.complete(Unit)
            release.await()
            if (ordering != Write.BEFORE_RESTORE) delegate.setUiLocaleTag(tag)
        }
    }

    @Test
    fun newerBackupChoiceWinsAfterAnEarlierSettingsWriteReturnsLate() = checkReceipt(false, "fr")

    @Test
    fun newerBackupChoiceWinsAfterAnEarlierOnboardingSystemSelectionReturnsLate() = checkReceipt(true, null)

    @Test
    fun laterSettingsWriteAppliesTheLanguageThatWonInStorage() = checkReceipt(false, "fr", Write.AFTER_RESTORE)

    @Test
    fun laterOnboardingSystemChoiceClearsTheRestoredLanguage() = checkReceipt(true, null, Write.AFTER_RESTORE)

    @Test
    fun unreadableSettingsReceiptDoesNotReplaceAnAlreadyAppliedLanguage() =
        checkReceipt(false, "fr", Write.FAILED_REREAD)

    @Test
    fun unreadableOnboardingReceiptDoesNotResetAnAlreadyAppliedLanguage() =
        checkReceipt(true, null, Write.FAILED_REREAD)

    @Test
    fun transientReadFailureRecoversCommittedLanguage() = checkReceipt(false, "fr", Write.RECOVERED_REREAD)

    @Test
    fun transientReadFailureRecoversCommittedSystemChoice() = checkReceipt(true, null, Write.RECOVERED_REREAD)

    @Test
    fun retryDoesNotApplyAChoiceSupersededAfterTheFirstRead() =
        checkReceipt(false, "fr", Write.SUPERSEDED_REREAD)

    @Test
    fun cancelledReceiptIsNeverRetriedOrApplied() = checkReceipt(false, "fr", Write.CANCELLED_REREAD)

    @Test
    fun blankManualLanguageClearsCommittedLocale() = checkReceipt(false, "  ", Write.AFTER_RESTORE)

    private fun checkReceipt(
        onboarding: Boolean,
        manualTag: String?,
        ordering: Write = Write.BEFORE_RESTORE,
    ) = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val previous = AppCompatDelegate.getApplicationLocales()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = PreferenceDataStoreFactory.create(scope = scope) {
            File(app.cacheDir, "late-manual.preferences_pb")
        }
        val settings = SettingsRepositoryImpl(store, mockk())
        val manager = BackupModule.provideAppBackupManager(
            app, store, mockk(), mockk(), mockk(), mockk(relaxed = true), mockk(), mockk(), mockk(), mockk(), mockk(),
        )
        val general = setOf(BackupCategory.GENERAL_SETTINGS)
        Dispatchers.setMain(UnconfinedTestDispatcher())
        if (ordering == Write.FAILED_REREAD) {
            mockkObject(PersistentLoggers)
            every { PersistentLoggers.warn(any(), any(), any()) } returns Unit
        }
        try {
            settings.setUiLocaleTag("ar")
            val restored = manager.export(general)
            settings.setUiLocaleTag("en")
            LocaleApplier.apply("en")
            val delayed = DelayedSettings(settings, ordering)
            val owner: ViewModel
            val select: (String?) -> Unit
            if (onboarding) {
                val viewModel = OnboardingViewModel(mockk(), mockk(), delayed)
                owner = viewModel
                select = viewModel::onLocaleSelect
            } else {
                val viewModel = SettingsViewModel(delayed)
                owner = viewModel
                select = viewModel::onUiLocaleSelect
            }
            val before = owner.viewModelScope.coroutineContext.job.children.toSet()
            val choice = manualTag?.takeUnless(String::isBlank)
            select(manualTag)
            val write = (owner.viewModelScope.coroutineContext.job.children.toSet() - before).single()
            delayed.admitted.await()
            val firstCommit = if (ordering == Write.BEFORE_RESTORE) choice else "en"
            assertEquals(firstCommit, settings.settings.first().uiLocaleTag)
            manager.import(restored, general)
            assertEquals("ar", settings.settings.first().uiLocaleTag)
            assertEquals("ar", AppCompatDelegate.getApplicationLocales().toLanguageTags())
            delayed.release.complete(Unit)
            write.join()
            val stored = if (ordering == Write.BEFORE_RESTORE || ordering == Write.SUPERSEDED_REREAD) {
                "ar"
            } else {
                choice
            }
            val effective = if (ordering == Write.AFTER_RESTORE || ordering == Write.RECOVERED_REREAD) {
                choice.orEmpty()
            } else {
                "ar"
            }
            assertEquals(stored, settings.settings.first().uiLocaleTag)
            assertEquals(effective, AppCompatDelegate.getApplicationLocales().toLanguageTags())
            verifyReceiptReads(ordering, delayed.receiptReads, onboarding, write.isCancelled)
            owner.viewModelScope.cancel()
        } finally {
            if (ordering == Write.FAILED_REREAD) unmockkObject(PersistentLoggers)
            AppCompatDelegate.setApplicationLocales(previous)
            Dispatchers.resetMain()
            scope.cancel()
        }
    }
    private fun verifyReceiptReads(ordering: Write, reads: Int, onboarding: Boolean, cancelled: Boolean) {
        when (ordering) {
            Write.FAILED_REREAD -> {
                assertEquals(2, reads)
                verifyReadFailure(onboarding)
            }
            Write.RECOVERED_REREAD, Write.SUPERSEDED_REREAD -> assertEquals(2, reads)
            Write.CANCELLED_REREAD -> {
                assertEquals(1, reads)
                assertEquals(true, cancelled)
            }
            else -> Unit
        }
    }

    private fun verifyReadFailure(onboarding: Boolean) {
        val tag = if (onboarding) "OnboardingViewModel" else "SettingsViewModel"
        val message = if (onboarding) "locale write failed" else "settings write failed"
        verify(exactly = 1) { PersistentLoggers.warn(tag, message, null) }
    }
}
