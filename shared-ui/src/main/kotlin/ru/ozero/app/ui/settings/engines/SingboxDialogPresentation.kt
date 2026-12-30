package ru.ozero.app.ui.settings.engines

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.DialogProperties

internal data class SingboxDialogPresentation(
    val modifier: Modifier = Modifier,
    val properties: DialogProperties = DialogProperties(),
)

internal val LocalSingboxDialogPresentation = staticCompositionLocalOf { SingboxDialogPresentation() }
