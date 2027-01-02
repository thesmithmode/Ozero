package ru.ozero.logging

import ru.ozero.enginescore.JournalFields

/** One instance per journal. Inspect continuations before slicing a tail or filtering by severity. */
internal class LegacyLogRedaction(private var foldedHeader: Boolean = false) {
    private var hostArray = false
    private var waitingForValue = false

    fun line(raw: String): String {
        val content = raw.trimStart()
        if (content.isEmpty()) return raw
        if (continuesArray(content)) {
            val suffix = JournalFields.afterHostArray(content)
            hostArray = suffix == null
            waitingForValue = false
            foldedHeader = false
            return "<redacted>" + suffix.orEmpty()
        }
        hostArray = JournalFields.startsHostArray(raw)
        val continued = waitingForValue || (foldedHeader && raw.length != content.length)
        if (continued && content.isNotEmpty() && !record.containsMatchIn(content)) {
            waitingForValue = content.equals("Bearer", true) || content.equals("Basic", true)
            return "<redacted>"
        }
        waitingForValue = JournalFields.needsValue(raw)
        foldedHeader = JournalFields.hasHeader(raw)
        return if (waitingForValue) "$raw <redacted>" else raw
    }

    private fun continuesArray(content: String): Boolean =
        (waitingForValue && content.startsWith('[')) ||
            (hostArray && (content.startsWith('"') || content.startsWith(']')) && !record.containsMatchIn(content))

    /** A missing rotation may end in any continuation state. Return a line only if all states agree. */
    internal class UnknownRotation {
        private var states = List(8) { flags ->
            LegacyLogRedaction(foldedHeader = flags and 1 != 0).apply {
                hostArray = flags and 2 != 0
                waitingForValue = flags and 4 != 0
            }
        }

        fun line(raw: String): String? {
            if (states.size == 1) return states.single().line(raw)
            var agreed: String? = states.first().line(raw)
            // Advance every state even after disagreement, as the next line may be unambiguous.
            for (index in 1 until states.size) {
                if (states[index].line(raw) != agreed) agreed = null
            }
            states = states.distinctBy { Triple(it.foldedHeader, it.hostArray, it.waitingForValue) }
            return agreed
        }
    }

    fun journal(text: String, sanitize: (String) -> String): String =
        text.lineSequence().joinToString("\n") { sanitize(line(it)) }

    private companion object {
        val record = Regex(
            """^(?:\d{4}-\d\d-\d\d[T ]|(?:TRACE|DEBUG|INFO|WARN|ERROR|VERBOSE) \[|LOGCAT |""" +
                """HTTP(?:/\S+)? \d{3}\b|at \S+\(|Caused by:|Suppressed:|"[^"]+"[ \t]*+:)""",
        )
    }
}
