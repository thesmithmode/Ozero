package ru.ozero.desktop

import java.io.IOException

internal fun windowsProcessLaunchFailureCode(failure: IOException): String {
    val visited = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
    var current: Throwable? = failure
    repeat(MAX_CAUSE_DEPTH) {
        val cause = current ?: return "unknown"
        if (!visited.add(cause)) return "unknown"
        if (cause is IOException) {
            val message = cause.message.orEmpty()
            val match = PROCESS_ERROR.matchEntire(message)
                ?: PIPE_ERROR.matchEntire(message)
                ?: PROCESS_FAILURE.matchEntire(message)
                ?: PIPE_FAILURE.matchEntire(message)
            if (match != null) {
                val code = match.groupValues[2].toLongOrNull()
                if (code != null && code <= MAX_WIN32_ERROR_CODE) {
                    return "${match.groupValues[1].lowercase()}-error-$code"
                }
            }
        }
        current = cause.cause
    }
    return "unknown"
}

private const val MAX_CAUSE_DEPTH = 8
private const val MAX_WIN32_ERROR_CODE = 4_294_967_295L
private val PROCESS_ERROR = Regex("(CreateProcess) error=([0-9]{1,10}),.*")
private val PIPE_ERROR = Regex("(CreatePipe) error=([0-9]{1,10}),.*")
private val PROCESS_FAILURE = Regex("(CreateProcess) failed, error=([0-9]{1,10})")
private val PIPE_FAILURE = Regex("(CreatePipe) failed, error=([0-9]{1,10})")
