package ru.ozero.desktop.vpn.core

/** Retain the original cause even when multiple cleanup steps report the same exception instance. */
internal fun Throwable?.withCleanupFailure(next: Throwable): Throwable {
    if (this == null) return next
    if (this !== next) addSuppressed(next)
    return this
}
