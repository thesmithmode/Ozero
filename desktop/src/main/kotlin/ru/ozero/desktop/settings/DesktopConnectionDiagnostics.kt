package ru.ozero.desktop.settings

/** Shared production path for recording a failed connection and its sanitized stack details. */
object DesktopConnectionDiagnostics {
    fun sanitizeMessage(message: String?, fallback: String): String =
        message
            ?.let(DesktopLogStore::sanitizeForDisplay)
            ?.take(2_048)
            ?.takeIf(String::isNotBlank)
            ?: fallback

    @Throws(java.io.IOException::class)
    fun recordFailure(store: DesktopLogStore, component: String, message: String, failure: Throwable) {
        if (failure is kotlinx.coroutines.CancellationException) return
        store.appendFailure(component, message, failure)
    }
}
