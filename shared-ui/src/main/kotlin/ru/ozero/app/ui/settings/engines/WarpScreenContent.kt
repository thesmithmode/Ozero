package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/** Shared WARP profile screen layout; platform adapters supply profile actions and dialogs. */
@Composable
fun WarpScreenContent(
    hasProfiles: Boolean,
    modifier: Modifier = Modifier,
    empty: @Composable BoxScope.() -> Unit,
    profiles: @Composable BoxScope.() -> Unit,
    profileActions: @Composable BoxScope.() -> Unit = {},
) {
    Box(modifier = modifier.fillMaxWidth()) {
        if (hasProfiles) {
            profiles()
            profileActions()
        } else {
            empty()
        }
    }
}
