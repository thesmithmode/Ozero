package ru.ozero.desktop.vpn.windows.service

import java.time.Instant

internal object WindowsNetworkServiceDiagnosticRenderer {
    private const val MAX_DIAGNOSTIC_MESSAGE_CHARS = 512
    private const val MAX_DIAGNOSTIC_STACK_FRAMES = 12
    private const val MAX_DIAGNOSTIC_CAUSES = 4
    private const val MAX_DIAGNOSTIC_SUPPRESSED = 4
    private val SECRET_ASSIGNMENT = Regex(
        "(?i)\\b(token|password|credential|secret|private[-_]?key|config|payload)\\b\\s*[:=]\\s*[^\\s,;]+",
    )
    private val URI_LITERAL = Regex("(?i)\\b(?:https?|socks5|wss?)://[^\\s]+")
    private val WINDOWS_PATH = Regex("(?i)\\b[A-Z]:\\\\(?:[^\\s\\\\]+\\\\)*[^\\s,;]+")

    fun renderFailure(category: String, failure: Throwable): String = buildString {
        append(Instant.now())
        append(" ")
        append(category)
        val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
        val causes = mutableListOf<Throwable>()
        var current: Throwable? = failure
        while (current != null && causes.size < MAX_DIAGNOSTIC_CAUSES && seen.add(current)) {
            causes += current
            current = current.cause
        }
        val suppressed = mutableListOf<Throwable>()
        val pending = java.util.ArrayDeque<Throwable>()
        causes.forEach { item -> item.suppressed.take(MAX_DIAGNOSTIC_SUPPRESSED).forEach(pending::addLast) }
        while (pending.isNotEmpty() && suppressed.size < MAX_DIAGNOSTIC_SUPPRESSED) {
            val item = pending.removeFirst()
            if (!seen.add(item)) continue
            suppressed += item
            item.cause?.let(pending::addLast)
            item.suppressed.take(MAX_DIAGNOSTIC_SUPPRESSED).forEach(pending::addLast)
        }
        // Emit all bounded messages first so long stacks cannot hide rollback failures.
        (causes.map { false to it } + suppressed.map { true to it }).forEach { (isSuppressed, item) ->
            append("\n")
            if (isSuppressed) append("Suppressed: ")
            append(item.javaClass.name.take(128))
            append(": ")
            append(sanitize(item.message.orEmpty()).take(MAX_DIAGNOSTIC_MESSAGE_CHARS))
        }
        (causes + suppressed).forEachIndexed { index, item ->
            append("\n  stack ")
            append(index + 1)
            item.stackTrace.take(MAX_DIAGNOSTIC_STACK_FRAMES).forEach { frame ->
                append("\n  at ")
                append(frame.className.take(96))
                append(".")
                append(frame.methodName.take(96))
                append("(")
                append(frame.fileName?.substringAfterLast('\\')?.substringAfterLast('/')?.take(128) ?: "?")
                append(":")
                append(frame.lineNumber)
                append(")")
            }
        }
        append("\n")
    }

    private fun sanitize(value: String): String = value
        .replace(SECRET_ASSIGNMENT, "$1=<redacted>")
        .replace(URI_LITERAL, "<uri-redacted>")
        .replace(WINDOWS_PATH, "<path-redacted>")
        .replace(Regex("[\\r\\n\\t]+"), " ")
}
