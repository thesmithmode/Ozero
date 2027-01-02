package ru.ozero.app.ui.onboarding

import androidx.lifecycle.viewModelScope
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.ozero.app.settings.UserFlagsRepository
import ru.ozero.app.ui.settings.LocaleApplier
import ru.ozero.app.ui.settings.engines.FakeSettingsRepo
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SettingsRepository
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class OnboardingCompletionOrderTest {
    private val flags = mockk<UserFlagsRepository>()
    private val bootstrap = mockk<FirstRunBootstrap>()
    private lateinit var model: OnboardingViewModel

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
        model = OnboardingViewModel(flags, bootstrap, FakeSettingsRepo())
    }

    @AfterEach
    fun tearDown() {
        model.viewModelScope.cancel()
        Dispatchers.resetMain()
    }

    @Test
    fun finishWaitsForCompletionFlagBeforeStartingBootstrap() = runTest {
        val persisted = CompletableDeferred<Unit>()
        coEvery { flags.markOnboardingCompleted() } coAnswers { persisted.await() }
        coEvery { bootstrap.runIfFirstStart() } returns Unit

        model.onFinish()
        assertFalse(model.state.value.completed)
        assertEquals(OnboardingCompletion.Saving, model.state.value.completion)
        model.onSkip()
        model.onFinish()
        runCurrent()
        coVerify(exactly = 1) { flags.markOnboardingCompleted() }
        coVerify(exactly = 0) { bootstrap.runIfFirstStart() }

        persisted.complete(Unit)
        runCurrent()
        assertTrue(model.state.value.completed)
        model.onFinish()
        runCurrent()
        coVerify(exactly = 1) { flags.markOnboardingCompleted() }
        coVerify(exactly = 1) { bootstrap.runIfFirstStart() }
    }

    @Test
    fun failedSkipStaysOnTheSamePageAndCanBeRetried() = runTest {
        coEvery { flags.markOnboardingCompleted() } throws IOException("disk full") andThen Unit
        model.onNext()
        model.onSkip()
        runCurrent()
        assertEquals(1, model.state.value.pageIndex)
        assertFalse(model.state.value.completed)
        assertEquals(OnboardingCompletion.Failed, model.state.value.completion)
        model.onSkip()
        runCurrent()
        assertTrue(model.state.value.completed)
        coVerify(exactly = 2) { flags.markOnboardingCompleted() }
        coVerify(exactly = 0) { bootstrap.runIfFirstStart() }
    }

    @Test
    fun nextAndLocaleClicksAlreadyQueuedBehindSkipCannotChangeThePendingPage() = runTest {
        val finish = CompletableDeferred<Unit>()
        var changedLocales = 0
        val settings = object : SettingsRepository by FakeSettingsRepo() {
            override suspend fun setUiLocaleTag(tag: String?) {
                changedLocales++
            }
        }
        model = OnboardingViewModel(flags, bootstrap, settings)
        coEvery { flags.markOnboardingCompleted() } coAnswers { finish.await() }
        model.onSkip()
        model.onNext()
        model.onLocaleSelect("en")
        runCurrent()
        assertEquals(0, changedLocales)
        assertEquals(0, model.state.value.pageIndex)
        finish.completeExceptionally(IOException("disk full"))
        runCurrent()
        assertEquals(OnboardingCompletion.Failed, model.state.value.completion)
        assertEquals(0, model.state.value.pageIndex)
        model.onNext()
        assertEquals(1, model.state.value.pageIndex)
    }

    @Test
    fun failedLocaleWriteDoesNotApplyUncommittedLanguageAndRetryDoesNotFinishOnboarding() = runTest {
        var attempts = 0
        val stored = MutableStateFlow(SettingsModel.DEFAULT.copy(uiLocaleTag = "en"))
        val repo = object : SettingsRepository by FakeSettingsRepo() {
            override val settings = stored

            override suspend fun setUiLocaleTag(tag: String?) {
                if (++attempts == 1) throw IOException("disk full")
                stored.value = stored.value.copy(uiLocaleTag = tag)
            }
        }
        model = OnboardingViewModel(flags, bootstrap, repo)
        mockkObject(LocaleApplier)
        try {
            every { LocaleApplier.apply("de") } returns Unit
            model.onLocaleSelect("de")
            runCurrent()
            assertEquals("en", stored.value.uiLocaleTag)
            assertEquals(OnboardingCompletion.Idle, model.state.value.completion)
            verify(exactly = 0) { LocaleApplier.apply(any()) }
            model.onLocaleSelect("de")
            runCurrent()
            assertEquals("de", stored.value.uiLocaleTag)
            verify(exactly = 1) { LocaleApplier.apply("de") }
            coVerify(exactly = 0) { flags.markOnboardingCompleted() }
        } finally {
            unmockkObject(LocaleApplier)
        }
    }

    @Test
    fun skipPersistsCompletionWithoutStartingBootstrap() = runTest {
        coEvery { flags.markOnboardingCompleted() } returns Unit
        assertFalse(model.state.value.completed)
        model.onSkip()
        runCurrent()
        assertTrue(model.state.value.completed)
        coVerify(exactly = 1) { flags.markOnboardingCompleted() }
        coVerify(exactly = 0) { bootstrap.runIfFirstStart() }
    }
}
