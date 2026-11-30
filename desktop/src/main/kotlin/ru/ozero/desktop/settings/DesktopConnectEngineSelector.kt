package ru.ozero.desktop.settings

internal fun selectDesktopConnectEngine(
    manualEngineId: String?,
    autoPriority: List<String>,
    isConfigured: (String) -> Boolean,
): String? = manualEngineId ?: autoPriority.firstOrNull(isConfigured)
