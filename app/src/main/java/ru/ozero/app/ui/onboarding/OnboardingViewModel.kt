package ru.ozero.app.ui.onboarding

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import ru.ozero.app.settings.UserFlagsRepository
import ru.ozero.app.ui.settings.LocaleApplier
import ru.ozero.enginescore.PersistentLoggers
import ru.ozero.enginescore.settings.SettingsRepository
import java.io.IOException
import javax.inject.Inject

@HiltViewModel
class OnboardingViewModel @Inject constructor(
    private val userFlags: UserFlagsRepository,
    private val bootstrap: FirstRunBootstrap,
    private val settingsRepository: SettingsRepository,
) : ViewModel() {

    private val _state = MutableStateFlow(OnboardingState())
    val state: StateFlow<OnboardingState> = _state.asStateFlow()

    val currentLocale: StateFlow<String?> = settingsRepository.settings
        .map { it.uiLocaleTag }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
            initialValue = null,
        )

    fun onLocaleSelect(tag: String?) {
        if (!_state.value.completion.acceptsInput) return
        viewModelScope.launch {
            try {
                settingsRepository.setUiLocaleTag(tag)
            } catch (_: IOException) {
                PersistentLoggers.warn("OnboardingViewModel", "locale write failed")
                return@launch
            }
            LocaleApplier.apply(tag)
        }
    }

    fun onNext() {
        val current = _state.value
        if (current.completion.acceptsInput && current.pageIndex < TOTAL_PAGES - 1) {
            _state.value = current.copy(pageIndex = current.pageIndex + 1)
        }
    }

    fun onSkip() = complete(runBootstrap = false)

    fun onFinish() = complete(runBootstrap = true)

    private fun complete(runBootstrap: Boolean) {
        val current = _state.value
        if (!current.completion.acceptsInput) return
        _state.value = current.copy(completion = OnboardingCompletion.Saving)
        viewModelScope.launch {
            try {
                userFlags.markOnboardingCompleted()
            } catch (_: IOException) {
                PersistentLoggers.warn("OnboardingViewModel", "completion write failed")
                _state.value = _state.value.copy(completion = OnboardingCompletion.Failed)
                return@launch
            } catch (cancelled: CancellationException) {
                _state.value = _state.value.copy(completion = OnboardingCompletion.Idle)
                throw cancelled
            }
            _state.value = _state.value.copy(completion = OnboardingCompletion.Done)
            if (runBootstrap) bootstrap.runIfFirstStart()
        }
    }

    companion object {
        const val TOTAL_PAGES: Int = 4
        private const val STOP_TIMEOUT_MS = 5_000L
    }
}

data class OnboardingState(
    val pageIndex: Int = 0,
    val completion: OnboardingCompletion = OnboardingCompletion.Idle,
) {
    val completed: Boolean get() = completion == OnboardingCompletion.Done
}

enum class OnboardingCompletion {
    Idle,
    Saving,
    Failed,
    Done;

    internal val acceptsInput: Boolean get() = this == Idle || this == Failed
}
