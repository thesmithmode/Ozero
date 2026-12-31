package ru.ozero.desktop.settings

import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember

@Composable
internal fun rememberDesktopSingboxSnackbar(
    preferencesError: String?,
    subscriptionError: String?,
    dialogOpen: Boolean,
    preferencesErrorEvent: Long,
): SnackbarHostState {
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(preferencesError, dialogOpen, preferencesErrorEvent) {
        if (preferencesError != null && !dialogOpen) {
            snackbar.showSnackbar(preferencesError, duration = SnackbarDuration.Long)
        }
    }
    LaunchedEffect(subscriptionError, dialogOpen) {
        if (subscriptionError != null && !dialogOpen) {
            snackbar.showSnackbar(subscriptionError, duration = SnackbarDuration.Long)
        }
    }
    return snackbar
}
