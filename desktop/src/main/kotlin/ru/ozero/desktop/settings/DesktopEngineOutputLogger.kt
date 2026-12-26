package ru.ozero.desktop.settings

import java.io.BufferedReader
import java.io.InputStream

/** Bounded WARN/ERROR capture for native engine output streams. */
internal class DesktopEngineOutputLogger(
    private val component: String,
    private val record: (DesktopLogStore.Level, String, String) -> Unit = { level, name, message ->
        DesktopLogStore().append(level, name, message)
    },
) {
    fun drain(input: InputStream, onLine: (String) -> Unit = {}): Thread =
        launchReader(input, onLine, {}, protocolOnly = false)

    /** Consume complete protocol lines, but never persist raw native output or truncated frames. */
    fun drainProtocol(input: InputStream, onFinished: () -> Unit, onLine: (String) -> Unit): Thread =
        launchReader(input, onLine, onFinished, protocolOnly = true)

    private fun launchReader(
        input: InputStream,
        onLine: (String) -> Unit,
        onFinished: () -> Unit,
        protocolOnly: Boolean,
    ): Thread = Thread({
        try {
            runCatching {
                input.bufferedReader(Charsets.UTF_8).use { reader -> capture(reader, onLine, protocolOnly) }
            }
        } finally {
            runCatching(onFinished)
        }
    }, "ozero-$component-output").apply {
        isDaemon = true
        start()
    }

    private fun capture(reader: BufferedReader, onLine: (String) -> Unit, protocolOnly: Boolean) {
        val rateLimit = EngineOutputRateLimit()
        var tokenContinues = false
        while (true) {
            val line = readBoundedLine(reader) ?: return
            val message = line.text.trim()
            if (message.isNotEmpty() && (!protocolOnly || !line.truncated)) runCatching { onLine(message) }
            if (protocolOnly || message.isEmpty()) {
                if (line.truncated) tokenContinues = true
                continue
            }

            // FPTN accepts whitespace inside base64. Track only a flag per stream, even across
            // rate-limited lines. A discarded suffix can contain a new token prefix. Hide the
            // entire ambiguous line, including the one that terminates a wrapped credential.
            val openToken = OPEN_FPTN.containsMatchIn(message)
            val redact = tokenContinues || openToken
            tokenContinues = line.truncated || openToken || (tokenContinues && BASE64_LINE.matches(message))
            if (rateLimit.tryAcquire()) recordLine(if (redact) "<redacted-uri>" else message, line.truncated)
        }
    }

    private fun recordLine(message: String, truncated: Boolean) {
        val suffix = if (truncated) " [строка усечена]" else ""
        val body = GO_LOG_PREFIX.replaceFirst(message, "")
        val informational = component == "MASQUE" && MASQUE_INFO_PREFIXES.any { body.startsWith(it) }
        val level = if (informational && !truncated) DesktopLogStore.Level.INFO else DesktopLogStore.Level.WARN
        val safeMessage = DesktopLogStore.sanitizeNetworkOutput(message)
        runCatching { record(level, component, safeMessage + suffix) }
    }

    private fun readBoundedLine(reader: BufferedReader): BoundedEngineLine? {
        val line = StringBuilder(MAX_LINE_CHARS)
        var overflow = false
        var sawCharacter = false
        while (true) {
            val next = reader.read()
            if (next < 0) return if (sawCharacter) BoundedEngineLine(line.toString(), overflow) else null
            if (next == '\n'.code) return BoundedEngineLine(line.toString(), overflow)
            sawCharacter = true
            if (line.length < MAX_LINE_CHARS) line.append(next.toChar()) else overflow = true
        }
    }

    private data class BoundedEngineLine(val text: String, val truncated: Boolean)

    private companion object {
        private const val BASE64_CHARS = """[a-zA-Z0-9+/\p{javaWhitespace}\p{Z}]"""
        val OPEN_FPTN = Regex("""(?i)fptnb?:$BASE64_CHARS*+\z""")
        val BASE64_LINE = Regex("""$BASE64_CHARS++""")
        val GO_LOG_PREFIX = Regex(
            """^\d{4}/\d{2}/\d{2} \d{2}:\d{2}:\d{2}(?:\.\d+)?(?: (?:[A-Za-z]{2,6}|[+-]\d{4}))?\s+""",
        )
        val MASQUE_INFO_PREFIXES = listOf(
            "Connected to MASQUE server",
            "SOCKS proxy listening on",
            "Establishing MASQUE connection to",
            "HTTP/2 mode enabled",
            "Using HTTP/2 endpoint",
            "Hint: l4-socks is faster",
        )
        const val MAX_LINE_CHARS = 2048
        const val MAX_LINES_PER_WINDOW = 120
        const val RATE_WINDOW_NANOS = 60_000_000_000L
    }

    private class EngineOutputRateLimit {
        private var windowStart = System.nanoTime()
        private var emitted = 0

        fun tryAcquire(now: Long = System.nanoTime()): Boolean {
            if (now - windowStart >= RATE_WINDOW_NANOS) {
                windowStart = now
                emitted = 0
            }
            if (emitted >= MAX_LINES_PER_WINDOW) return false
            emitted++
            return true
        }
    }
}
