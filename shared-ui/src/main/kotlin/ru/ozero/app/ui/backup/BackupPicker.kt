package ru.ozero.app.ui.backup

internal class BackupPicker<T : Enum<*>>(
    val title: String,
    val labels: Map<T, String>,
    val available: Set<T>,
    val initiallySelected: Set<T>,
    val confirmLabel: String,
    val cancelLabel: String,
    val onConfirm: (Set<T>) -> Unit,
    val onDismiss: () -> Unit = {},
    val confirmEnabled: Boolean = true,
    val replacementWarnings: Map<T, String> = emptyMap(),
)
