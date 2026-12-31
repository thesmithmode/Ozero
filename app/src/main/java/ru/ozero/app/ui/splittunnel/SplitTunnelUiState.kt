package ru.ozero.app.ui.splittunnel

import androidx.compose.ui.graphics.ImageBitmap
import ru.ozero.enginescore.settings.SplitTunnelMode

sealed interface SplitTunnelUiState {
    data object Loading : SplitTunnelUiState

    data class Content(
        val mode: SplitTunnelMode,
        val query: String,
        val apps: List<AppRow>,
        val selectedCount: Int = 0,
        val editable: Boolean = true,
    ) : SplitTunnelUiState
}

data class AppRow(
    val packageName: String,
    val label: String,
    val isSystem: Boolean,
    val included: Boolean,
    val icon: ImageBitmap? = null,
    val iconRevision: Int = 0,
)
