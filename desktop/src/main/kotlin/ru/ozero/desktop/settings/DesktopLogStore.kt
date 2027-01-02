package ru.ozero.desktop.settings

import org.json.JSONException
import ru.ozero.enginescore.JournalFields
import ru.ozero.enginescore.SubscriptionLogRedaction
import ru.ozero.logging.LegacyLogRedaction
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.net.URI
import java.time.Clock
import java.time.Instant
import java.time.format.DateTimeFormatter

class DesktopLogStore(
    file: Path = DesktopPaths.current.log(),
    private val clock: Clock = Clock.systemUTC(),
) {
    private val logFile = file.toAbsolutePath().normalize()
    private val directory = logFile.parent
        ?: throw IllegalArgumentException("Log file must have a parent directory")
    private val backupFile = logFile.resolveSibling(logFile.fileName.toString() + ".1")

    @Throws(IOException::class)
    fun append(level: Level, component: String, message: String) {
        val safeComponent = sanitizeForDisplay(component).take(MAX_COMPONENT_LENGTH).ifBlank { "Desktop" }
        val safeMessage = sanitizeForDisplay(message).take(MAX_MESSAGE_LENGTH).ifBlank { "(empty)" }
        val line = "${TIMESTAMP.format(Instant.now(clock))} ${level.name} [$safeComponent] $safeMessage\n"
            .toByteArray(Charsets.UTF_8)

        synchronized(FILE_LOCK) {
            Files.createDirectories(directory)
            DesktopPrivateFiles.restrictDirectory(directory)
            validateRegularFile(logFile)
            validateRegularFile(backupFile)
            rotateIfNeeded(line.size.toLong())
            if (!Files.exists(logFile, LinkOption.NOFOLLOW_LINKS)) DesktopPrivateFiles.create(logFile)
            DesktopPrivateFiles.restrictFile(logFile)
            Files.newOutputStream(
                logFile,
                StandardOpenOption.WRITE,
                StandardOpenOption.APPEND,
            ).use { output -> output.write(line) }
        }
    }

    internal fun appendCaughtFailure(component: String, operation: String, failure: Throwable) {
        val detail = exceptionDetail(failure)
        append(Level.ERROR, component, "$operation: ${failure.javaClass.name}$detail")
    }

    @Throws(IOException::class)
    fun appendFailure(component: String, message: String, failure: Throwable) {
        append(Level.ERROR, component, message)
        val pending = ArrayDeque<Pair<String, Throwable>>()
        val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
        pending.addLast("failure" to failure)
        var records = 0
        while (pending.isNotEmpty() && records < MAX_FAILURE_RECORDS) {
            val (kind, current) = pending.removeFirst()
            if (!seen.add(current)) continue
            val type = current.javaClass.name
            val detail = exceptionDetail(current)
            append(Level.ERROR, component, "$kind: $type$detail")
            records++
            current.stackTrace.take(MAX_FAILURE_STACK_FRAMES).forEach { frame ->
                if (records >= MAX_FAILURE_RECORDS) return@forEach
                append(Level.ERROR, component, "  at $frame")
                records++
            }
            current.suppressed.take(MAX_FAILURE_CAUSES).forEach { suppressed ->
                pending.addLast("suppressed" to suppressed)
            }
            current.cause?.let { cause -> pending.addLast("caused by" to cause) }
        }
    }

    @Throws(IOException::class)
    fun readRecent(limit: Int = MAX_RECENT_LINES): List<String> {
        require(limit in 1..MAX_RECENT_LINES) { "Log line limit is out of range" }
        synchronized(FILE_LOCK) {
            validateRegularFile(backupFile)
            validateRegularFile(logFile)
            if (Files.exists(backupFile, LinkOption.NOFOLLOW_LINKS) &&
                Files.exists(logFile, LinkOption.NOFOLLOW_LINKS)
            ) {
                independentCurrentTail(logFile, limit)?.let { return it.map(::sanitizeForDisplay) }
            }
            val tail = ArrayDeque<String>(limit)
            val privacy = LegacyLogRedaction()
            for (file in listOf(backupFile, logFile)) {
                if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) continue
                Files.newBufferedReader(file, Charsets.UTF_8).useLines { lines ->
                    lines.forEach { line ->
                        if (tail.size == limit) tail.removeFirst()
                        tail.addLast(privacy.line(line))
                    }
                }
            }
            return tail.map(::sanitizeForDisplay)
        }
    }

    @Throws(IOException::class)
    fun clear() {
        synchronized(FILE_LOCK) {
            validateRegularFile(logFile)
            validateRegularFile(backupFile)
            Files.deleteIfExists(logFile)
            Files.deleteIfExists(backupFile)
        }
    }

    fun location(): Path = logFile

    private fun rotateIfNeeded(incomingBytes: Long) {
        if (!Files.exists(logFile, LinkOption.NOFOLLOW_LINKS)) return
        val currentSize = Files.size(logFile)
        if (currentSize + incomingBytes <= MAX_FILE_SIZE_BYTES) return
        DesktopPrivateFiles.restrictFile(logFile)
        Files.deleteIfExists(backupFile)
        if (currentSize == 0L) {
            Files.deleteIfExists(logFile)
        } else {
            Files.move(logFile, backupFile, StandardCopyOption.ATOMIC_MOVE)
        }
    }

    private fun validateRegularFile(path: Path) {
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS) &&
            !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
        ) {
            throw IOException("Desktop log path is not a regular file")
        }
    }

    enum class Level { INFO, WARN, ERROR }

    companion object {
        const val MAX_FILE_SIZE_BYTES = 1_048_576L
        const val MAX_RECENT_LINES = 500
        private const val MAX_FAILURE_RECORDS = 80
        private const val MAX_FAILURE_STACK_FRAMES = 24
        private const val MAX_FAILURE_CAUSES = 4
        private const val MAX_COMPONENT_LENGTH = 48
        private const val MAX_MESSAGE_LENGTH = 2_048
        private val FILE_LOCK = Any()
        private val TIMESTAMP = DateTimeFormatter.ISO_INSTANT
        private val CONTROL_CHARACTERS = Regex("[\\p{Cc}]")
        private val USERINFO_URI = Regex("(?i)(\\b[a-z][a-z0-9+.-]*://)[^\\s/@]+(?::[^\\s/@]*)?@([^\\s/]+)")
        private const val EMAIL_LOCAL_CHAR = """[\p{L}\p{N}.!#$%&'*+/=?^_`{|}~-]"""

        // Inspect a candidate local part once, instead of retrying at every character of a long token.
        private val EMAIL_ADDRESS = Regex(
            """(?<!$EMAIL_LOCAL_CHAR)$EMAIL_LOCAL_CHAR++@[\p{L}\p{N}-]++(?:\.[\p{L}\p{N}-]++)+""",
        )
        private val PROXY_URI = Regex(
            """(?i)\b(?:vless|vmess|trojan|ss|hysteria2?|hy2|tuic|anytls|naive\+https?|wireguard|wg|awg)://""" +
                """[^\s"<>]++""",
        )

        // FPTN accepts whitespace inside base64; keep ordinary "FPTN: ..." diagnostic labels intact.
        private const val TOKEN_SPACE = """[\p{javaWhitespace}\p{Z}]"""
        private val FPTN_TOKEN = Regex(
            """(?i)\bfptnb?:(?:$TOKEN_SPACE++(?=(?:[a-z0-9+/]$TOKEN_SPACE*+){16}|""" +
                """(?:[a-z0-9+/]$TOKEN_SPACE*+){2,}+={1,2}))?""" +
                """(?!fptnb?:)[a-z0-9+/]++(?:$TOKEN_SPACE++(?!fptnb?:)[a-z0-9+/]++)*+""" +
                """(?:$TOKEN_SPACE*+=$TOKEN_SPACE*+=?)?""",
        )

        private const val SENSITIVE_NAME =
            "${JournalFields.SECRET}|${JournalFields.ADDRESS}|refresh[_-]?token|id[_-]?token|" +
                "client[_-]?secret|api[_-]?key|client[_-]?jwt|secret|jwt"

        // A whitespace-wrapped FPTN value must be hidden before assignment masking consumes its prefix.
        private val FPTN_ASSIGNMENT = Regex(
            """(?i)\b($SENSITIVE_NAME)\b["']?[ \t]*+[:=][ \t]*+""" +
                """(?:(?:Bearer|Basic)[ \t]++)?""" + FPTN_TOKEN.pattern,
        )

        private val BEARER_FPTN = Regex("""(?i)\bBearer[ \t]++""" + FPTN_TOKEN.pattern)

        private val SENSITIVE_ASSIGNMENT = Regex(
            """(?i)\b($SENSITIVE_NAME)\b["']?[ \t]*+[:=][ \t]*+""" +
                """(?!(?:(?:Bearer|Basic)[ \t]++)?fptnb?:)""" +
                """(?:(?:Bearer|Basic)[ \t]++)?""" + SubscriptionLogRedaction.FIELD_VALUE,
        )
        private val BEARER_TOKEN = Regex("(?i)\\bBearer\\s+(?!fptnb?:)[A-Za-z0-9._~+/-]+=*")
        private val JWT = Regex("\\b[A-Za-z0-9_-]{16,}\\.[A-Za-z0-9_-]{16,}\\.[A-Za-z0-9_-]{8,}\\b")
        private val EXCEPTION_URI = Regex(
            SubscriptionLogRedaction.httpUrl.pattern + """|\b[a-z][a-z0-9+.-]*://[^\s"'<>]+""",
        )
        private val ABSOLUTE_PATH = Regex("""(?i)(?<![a-z0-9])(?:[a-z]:[\\/]|\\\\|/|~/)[^\s<>"',;]+""")
        private val SERVER_ADDRESS = Regex(
            """(?i)(?<![a-z0-9_.])(?:(?:[a-z0-9-]+\.)+[a-z0-9-]+\.?|""" +
                """\[[a-f0-9:%_.-]+]|[a-f0-9]*:(?:[a-f0-9]*:)+[a-f0-9]*)(?::[0-9]+)?""",
        )
        private val CLOCK_TIME = Regex("\\d{2}:\\d{2}:\\d{2}")
        private val LONG_TOKEN = Regex("[A-Za-z0-9+/_=-]{32,}")

        // Keep only the broker's validated correlation ID; opaque UUID-shaped values remain redacted.
        private val SAFE_LINUX_HELPER_REQUEST_ID = Regex(
            "\\bRemote helper (?:start|stop|request)(?: mode=[a-z0-9-]+)? " +
                "(requestId=[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})(?= failed:)",
        )
        private val STACK_TRACE_METHOD =
            Regex(
                "(\\bat )([A-Za-z_$][A-Za-z0-9_$]*(?:\\.[A-Za-z_$][A-Za-z0-9_$]*)*)" +
                    "\\.([^()]+)(\\()",
            )

        private data class RedactionSpan(val start: Int, val end: Int, val flags: Int)

        // Mask a whole overlapping group before a URI or cookie parser can discard an FPTN prefix.
        private fun maskFptnCrossingBoundaries(value: String): String {
            if (!value.contains("fptn", ignoreCase = true)) {
                return value
            }
            val spans = buildList<RedactionSpan> {
                fun collect(pattern: Regex, flags: Int) {
                    pattern.findAll(value).forEach { add(RedactionSpan(it.range.first, it.range.last + 1, flags)) }
                }
                collect(FPTN_TOKEN, 1)
                collect(EXCEPTION_URI, 2)
                collect(PROXY_URI, 2)
                collect(SENSITIVE_ASSIGNMENT, 0)
                collect(BEARER_TOKEN, 0)
            }.sortedBy { it.start }
            if (spans.isEmpty()) return value
            val output = StringBuilder(value.length)
            var start = spans.first().start
            var end = spans.first().end
            var flags = spans.first().flags
            var written = 0
            fun appendGroup() {
                output.append(value, written, start)
                if (flags == 3) {
                    val proxy = PROXY_URI.find(value, start)?.takeIf { it.range.first == start }
                    val uri = EXCEPTION_URI.find(value, start)?.takeIf { it.range.first == start }
                    val replacement = if (proxy == null && uri != null) {
                        uriServerIdentifier(uri.value)
                    } else {
                        "<redacted-uri>"
                    }
                    output.append(replacement)
                } else {
                    output.append(value, start, end)
                }
                written = end
            }
            for (span in spans.drop(1)) {
                if (span.start < end) {
                    end = maxOf(end, span.end)
                    flags = flags or span.flags
                } else {
                    appendGroup()
                    start = span.start
                    end = span.end
                    flags = span.flags
                }
            }
            appendGroup()
            output.append(value, written, value.length)
            return output.toString()
        }

        private fun maskCredentials(value: String, restrictUris: Boolean): String {
            val masked = maskFptnCrossingBoundaries(value)
            val lines = if ('\n' in masked || '\r' in masked) {
                LegacyLogRedaction().journal(masked) { it }
            } else {
                masked
            }
            val prepared = SubscriptionLogRedaction.maskFields(lines)
                .replace(CONTROL_CHARACTERS, " ")
                .replace(PROXY_URI, "<redacted-uri>")
            val uris = if (restrictUris) {
                prepared.replace(EXCEPTION_URI) { uriServerIdentifier(it.value) }
            } else {
                prepared.replace(SubscriptionLogRedaction.httpUrl) { displayHttpUrl(it.value) }
                    .replace(USERINFO_URI, "\$1<redacted>@\$2")
            }
            return uris
                .replace(SENSITIVE_ASSIGNMENT, "\$1=<redacted>")
                .replace(EMAIL_ADDRESS, "<redacted-email>")
                .replace(BEARER_TOKEN, "Bearer <redacted>")
                .replace(FPTN_ASSIGNMENT, "\$1=<redacted>")
                .replace(BEARER_FPTN, "Bearer <redacted>")
                .replace(FPTN_TOKEN, "<redacted-uri>")
        }

        internal fun sanitizeForDisplay(value: String): String =
            finishSanitizing(maskCredentials(value, restrictUris = false))

        private fun finishSanitizing(value: String): String {
            val safe = value.replace(JWT, "<redacted-token>")
            val stackIdentifierRanges = STACK_TRACE_METHOD.findAll(safe).map { match ->
                match.groups[2]!!.range.first..match.groups[3]!!.range.last
            }.toList()
            val safeRequestIdRanges = SAFE_LINUX_HELPER_REQUEST_ID.findAll(safe).map { match ->
                match.groups[1]!!.range
            }.toList()
            return LONG_TOKEN.replace(safe) { token ->
                val isStackIdentifier = stackIdentifierRanges.any { range ->
                    token.range.first >= range.first && token.range.last <= range.last
                }
                val isSafeRequestId = safeRequestIdRanges.any { range ->
                    token.range.first >= range.first && token.range.last <= range.last
                }
                if (isStackIdentifier || isSafeRequestId) token.value else "<redacted-token>"
            }
        }

        internal fun sanitizeNetworkOutput(value: String): String = sanitizeSensitiveNetworkText(value, false)

        private fun sanitizeSensitiveNetworkText(value: String, redactClock: Boolean): String = finishSanitizing(
            maskCredentials(value, restrictUris = true)
                .replace(ABSOLUTE_PATH) { stableIdentifier("path", it.value) }
                .replace(SERVER_ADDRESS) { match ->
                    if (!redactClock && CLOCK_TIME.matches(match.value)) {
                        match.value
                    } else {
                        stableIdentifier("srv", match.value)
                    }
                },
        )

        private fun exceptionDetail(failure: Throwable): String {
            val message = when (failure) {
                is JSONException -> "Invalid serialized data"
                is java.net.UnknownHostException -> "Host lookup failed"
                else -> failure.message ?: return ""
            }
            return ": ${sanitizeSensitiveNetworkText(message, true)}"
        }

        private fun stableIdentifier(kind: String, value: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            val fingerprint = digest.take(4).joinToString("") { byte -> "%02x".format(byte) }
            return "$kind#$fingerprint"
        }

        private fun displayHttpUrl(value: String): String {
            val uri = runCatching { URI(value) }.getOrNull() ?: return "<redacted-url>"
            if (uri.rawUserInfo == null || uri.host == null) return "<redacted-url>"
            return "${uri.scheme}://<redacted>@${uri.host}"
        }

        private fun uriServerIdentifier(value: String): String {
            val parsed = runCatching { URI(value) }.getOrNull() ?: return "<redacted-uri>"
            val host = parsed.host?.takeIf(String::isNotBlank) ?: return "<redacted-uri>"
            val scheme = parsed.scheme?.lowercase() ?: "url"
            return "$scheme ${stableIdentifier("srv", host)}"
        }
    }
}

private fun independentCurrentTail(file: Path, limit: Int): List<String>? {
    val tail = ArrayDeque<String>(limit)
    val privacy = LegacyLogRedaction.UnknownRotation()
    Files.newBufferedReader(file, Charsets.UTF_8).useLines { lines ->
        lines.forEach { raw ->
            val line = privacy.line(raw)
            if (line == null) {
                tail.clear()
            } else {
                if (tail.size == limit) tail.removeFirst()
                tail.addLast(line)
            }
        }
    }
    return tail.takeIf { it.size == limit }?.toList()
}
