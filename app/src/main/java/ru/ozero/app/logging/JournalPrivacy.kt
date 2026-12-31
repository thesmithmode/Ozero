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

/** Keep the byte window bounded while inspecting the header just before a folded value. */
internal fun readJournalTail(current: File?, previous: File?, maxBytes: Long): String {
    if (maxBytes <= 0) return ""
    val window = maxBytes.coerceAtMost(Long.MAX_VALUE - CONTEXT_BYTES) + CONTEXT_BYTES
    val raw = LogTailReader.readTail(current, previous, window, separateRecords = true)
    val bytes = raw.toByteArray()
    if (bytes.size <= maxBytes) return sanitizeJournal(raw)

    val offset = bytes.size - maxBytes.toInt()
    val prefix = bytes.decodeToString(0, offset)
    val tail = bytes.decodeToString(offset)
    val truncated = bytes.size >= window
    val privacy = LegacyLogRedaction(foldedHeader = truncated)
    val history = prefix.split('\n')
    history.drop(if (truncated) 1 else 0).dropLast(1).forEach { privacy.line(it.trimEnd('\r')) }
    val partial = history.last().trimStart('\u0000')
    val lines = tail.lineSequence().iterator()
    val first = lines.next()
    val safeFirst = LogSanitizer.sanitize(privacy.line(partial + first))
    return buildString {
        append(
            when {
                partial.isEmpty() -> safeFirst
                truncated && history.size == 1 -> "<redacted>"
                safeFirst.endsWith(first) -> first
                else -> "<redacted>"
            },
        )
        for (line in lines) append('\n').append(LogSanitizer.sanitize(privacy.line(line)))
    }
}
