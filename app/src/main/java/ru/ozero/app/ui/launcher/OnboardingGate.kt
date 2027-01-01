package ru.ozero.app.ui.launcher

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import ru.ozero.app.logging.AppLogger
import ru.ozero.app.settings.UserFlagsRepository
import ru.ozero.app.ui.onboarding.OnboardingScreen

private const val TAG = "OnboardingGate"

@Composable
fun OnboardingGate(
    userFlags: UserFlagsRepository,
    main: @Composable () -> Unit,
) {
    OnboardingGate(
        userFlags = userFlags,
        main = main,
        onboardingContent = { onCompleted -> OnboardingScreen(onCompleted = onCompleted) },
    )
}

@Composable
internal fun OnboardingGate(
    userFlags: UserFlagsRepository,
    main: @Composable () -> Unit,
    onboardingContent: @Composable (onCompleted: () -> Unit) -> Unit,
) {
    var completed by remember(userFlags) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(userFlags) {
        completed = try {
            userFlags.isOnboardingCompleted()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            AppLogger.w(TAG, "isOnboardingCompleted threw — пропускаю онбординг", failure)
            true
        }
    }
    when (completed) {
        null -> Unit
        false -> onboardingContent { completed = true }
        true -> main()
    }
}
