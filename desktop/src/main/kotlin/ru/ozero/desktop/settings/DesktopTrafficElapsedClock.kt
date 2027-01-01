package ru.ozero.desktop.settings

import kotlin.time.TimeSource

internal object DesktopTrafficElapsedClock {
    private val origin = TimeSource.Monotonic.markNow()

    fun now(): Long = origin.elapsedNow().inWholeMilliseconds
}
