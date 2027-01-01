package ru.ozero.app.logging

import java.io.File
import ru.ozero.enginescore.LogSanitizer
import ru.ozero.logging.LegacyLogRedaction

internal fun sanitizeJournal(text: String): String =
    LegacyLogRedaction().journal(text, LogSanitizer::sanitize)

internal fun sanitizeRecord(text: String): String {
    if ('\n' !in text && '\r' !in text) return LogSanitizer.sanitize(LegacyLogRedaction().line(text))
    return LogSanitizer.sanitize(sanitizeJournal(text).replace('\n', ' '))
}

private const val CONTEXT_BYTES = 4096L

/** Retry with one extra page only when the first window cannot establish the visible record's context. */
internal fun readJournalTail(current: File?, previous: File?, maxBytes: Long): String {
    if (maxBytes <= 0) return ""
    fun read(context: Long, proveSparsePrefix: Boolean): JournalTail {
        val window = maxBytes.coerceAtMost(Long.MAX_VALUE - context) + context
        val bounded = LogTailReader.window(
            current, previous, window, separateRecords = true, proveSparsePrefix = proveSparsePrefix,
        )
        return formatJournalTail(bounded, maxBytes)
    }
    val first = read(CONTEXT_BYTES, proveSparsePrefix = false)
    return if (first.ambiguous) read(CONTEXT_BYTES * 2, proveSparsePrefix = true).text else first.text
}

private data class JournalTail(val text: String, val ambiguous: Boolean)

private fun formatJournalTail(bounded: LogTailReader.Window, maxBytes: Long): JournalTail {
    if (bounded.text.isEmpty()) return JournalTail("", false)
    val bytes = bounded.text.toByteArray()
    if (bytes.size <= maxBytes &&
        !bounded.mayHaveOmittedPrefix
    ) {
        return JournalTail(sanitizeJournal(bounded.text), false)
    }
    val offset = (bytes.size - maxBytes).coerceAtLeast(0).toInt()
    val history = bytes.decodeToString(0, offset).lines()
    val lines = bytes.decodeToString(offset).lineSequence().iterator()
    val truncated = bounded.mayHaveOmittedPrefix
    val redact: (String) -> String? =
        if (truncated) LegacyLogRedaction.UnknownRotation()::line else LegacyLogRedaction()::line
    history.drop(if (truncated) 1 else 0).dropLast(1).forEach { redact(it.trimEnd('\r')) }

    var ambiguous = false
    fun display(line: String?): String {
        if (line != null) return LogSanitizer.sanitize(line)
        ambiguous = true
        return "<redacted>"
    }
    val partial = history.last().trimStart('\u0000')
    val first = lines.next()
    val safeFirst = display(if (truncated && history.size == 1) null else redact(partial + first))
    val result = buildString {
        append(
            when {
                partial.isEmpty() -> safeFirst
                safeFirst.endsWith(first) && !ambiguous -> first
                else -> "<redacted>"
            },
        )
        for (line in lines) append('\n').append(display(redact(line)))
    }
    return JournalTail(result, ambiguous)
}
