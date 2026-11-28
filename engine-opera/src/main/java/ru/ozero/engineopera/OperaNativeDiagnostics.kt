package ru.ozero.engineopera

internal object OperaNativeDiagnostics {
    fun category(line: String): String? {
        val diagnostic = line.substringAfter("CRITICAL ", "")
        return when {
            diagnostic.startsWith("All API proxy candidates failed") -> "api bootstrap failed"
            diagnostic.startsWith("Failed to start:") -> "listener startup failed"
            diagnostic.startsWith("Unable to parse bundled certificate") -> "bundled CA rejected"
            else -> null
        }
    }
}
