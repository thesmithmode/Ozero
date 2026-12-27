package ru.ozero.desktop.settings

import androidx.compose.runtime.Composable

data class DesktopMasqueHeader(
    val onBack: () -> Unit = {},
    val content: @Composable () -> Unit = {},
)
