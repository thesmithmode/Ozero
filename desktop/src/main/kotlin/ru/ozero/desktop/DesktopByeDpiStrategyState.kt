package ru.ozero.desktop

import ru.ozero.desktop.engines.byedpi.DesktopByeDpiStrategyResult

internal data class DesktopByeDpiStrategyState(
    val running: Boolean = false,
    val cleanupPending: Boolean = false,
    val groupName: String? = null,
    val total: Int = 0,
    val results: List<DesktopByeDpiStrategyResult> = emptyList(),
    val error: String? = null,
)
