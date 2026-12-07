package ru.ozero.desktop.settings

import java.io.InputStream

/** Bounded WARN/ERROR capture for native engine output streams. */
internal class DesktopEngineOutputLogger(
    private val component: String,
    private val record: (DesktopLogStore.Level, String, String) -> Unit = { level, name, message ->
        DesktopLogStore().append(level, name, message)
    },
) {
    fun drain(input: InputStream, onLine: (String) -> Unit = {}): Thread = Thread({
            var emitted = 0
            var windowStart = System.nanoTime()
            runCatching {
                input.bufferedReader(Charsets.UTF_8).use { reader ->
                    while (true) {
                        val line = StringBuilder(MAX_LINE_CHARS)
                        var overflow = false
                        var sawCharacter = false
                        while (true) {
                            val next = reader.read()
                            if (next < 0 || next == '\n'.code) break
                            sawCharacter = true
                            if (line.length < MAX_LINE_CHARS) line.append(next.toChar()) else overflow = true
                        }
                        if (!sawCharacter && line.isEmpty()) break
                        val message = line.toString().trim()
                        if (message.isEmpty()) continue
                        runCatching { onLine(message) }
                        val now = System.nanoTime()
                        if (now - windowStart >= RATE_WINDOW_NANOS) {
                            windowStart = now
                            emitted = 0
                        }
                        if (emitted >= MAX_LINES_PER_WINDOW) continue
                        emitted++
                        val suffix = if (overflow) " [строка усечена]" else ""
                        runCatching { record(DesktopLogStore.Level.WARN, component, message + suffix) }
                    }
                }
            }
        }, "ozero-$component-output").apply {
            isDaemon = true
            start()
        }

    private companion object {
        const val MAX_LINE_CHARS = 2048
        const val MAX_LINES_PER_WINDOW = 120
        const val RATE_WINDOW_NANOS = 60_000_000_000L
    }
}
