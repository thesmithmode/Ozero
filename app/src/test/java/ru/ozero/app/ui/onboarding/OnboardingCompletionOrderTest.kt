package ru.ozero.app.ui.onboarding

import androidx.lifecycle.viewModelScope
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.ozero.app.settings.UserFlagsRepository
import ru.ozero.app.ui.settings.engines.FakeSettingsRepo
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
        assertTrue(model.state.value.completed)
        runCurrent()
        coVerify(exactly = 1) { flags.markOnboardingCompleted() }
        coVerify(exactly = 0) { bootstrap.runIfFirstStart() }

        persisted.complete(Unit)
        runCurrent()
        coVerify(exactly = 1) { bootstrap.runIfFirstStart() }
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
