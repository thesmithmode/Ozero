package ru.ozero.desktop.vpn.linux

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import org.json.JSONObject
import org.json.JSONTokener
import ru.ozero.desktop.settings.DesktopLogStore

internal fun parseHelperFrame(line: String): JSONObject {
    require('\u0000' !in line)
    val parser = JSONTokener(line)
    val frame = JSONObject(parser)
    require(parser.nextClean() == '\u0000')
    return frame
}

internal fun JSONObject.integer(key: String): Long? = when (val value = opt(key)) {
    is Int -> value.toLong()
    is Long -> value
    else -> null
}

private fun diagnosticFrame(line: String): JSONObject? = runCatching {
    if (line.length > MAX_DIAGNOSTIC_FRAME_BYTES) return null
    if (line.toByteArray(Charsets.UTF_8).size > MAX_DIAGNOSTIC_FRAME_BYTES) return null
    parseHelperFrame(line)
}.getOrNull()

internal fun parseLinuxHelperDiagnosticFrame(line: String): Throwable? =
    diagnosticFrame(line)?.let(::parseLinuxHelperDiagnosticFrame)

private fun parseLinuxHelperDiagnosticFrame(frame: JSONObject): Throwable? = runCatching {
    val fields = frame.keys().asSequence().toSet()
    if (!fields.containsAll(DIAGNOSTIC_REQUIRED_FIELDS) || fields.any { it !in DIAGNOSTIC_FIELDS }) return null
    if (frame.opt("event") != "diagnostic" || frame.integer("version") != 1L) return null
    val operation = frame.get("operation") as? String ?: return null
    if (operation !in setOf("start", "stop", "request")) return null
    val requestContext = diagnosticContext(frame) ?: return null
    val type = frame.get("type") as? String ?: return null
    if (type.length !in 1..MAX_DIAGNOSTIC_TYPE_LENGTH || !DIAGNOSTIC_TYPE.matches(type)) return null
    val rawMessage = frame.get("message") as? String ?: return null
    if (rawMessage.length > MAX_DIAGNOSTIC_MESSAGE_LENGTH) return null
    val message = DesktopLogStore.sanitizeForDisplay(rawMessage).take(MAX_DIAGNOSTIC_MESSAGE_LENGTH)
    val remoteStack = diagnosticStack(frame) ?: return null
    IOException("Remote helper $operation$requestContext failed: $type: $message")
        .apply { stackTrace = remoteStack }
}.getOrNull()

private fun diagnosticContext(frame: JSONObject): String? {
    if (!frame.has("requestId") && !frame.has("mode")) return ""
    if (!frame.has("requestId") || !frame.has("mode")) return null
    val requestIdValue = frame.opt("requestId")
    val requestId = if (requestIdValue == JSONObject.NULL) {
        null
    } else {
        requestIdValue as? String ?: return null
    }
    if (requestId != null && !DIAGNOSTIC_REQUEST_ID.matches(requestId)) return null
    val modeValue = frame.opt("mode")
    val mode = if (modeValue == JSONObject.NULL) {
        null
    } else {
        modeValue as? String ?: return null
    }
    if (mode != null && mode !in DIAGNOSTIC_MODES) return null
    return buildString {
        if (mode != null) append(" mode=$mode")
        if (requestId != null) append(" requestId=$requestId")
    }
}

private fun diagnosticStack(frame: JSONObject): Array<StackTraceElement>? {
    val rawStack = frame.getJSONArray("stack")
    if (rawStack.length() > MAX_DIAGNOSTIC_STACK_FRAMES) return null
    return Array(rawStack.length()) { index ->
        val item = rawStack.getJSONObject(index)
        if (item.keys().asSequence().toSet() != DIAGNOSTIC_STACK_FIELDS) return null
        val rawFile = item.getString("file")
        val rawFunction = item.getString("function")
        val rawLine = item.integer("line") ?: return null
        if (rawFile.length > MAX_DIAGNOSTIC_FILE_LENGTH) return null
        if (rawFunction.length !in 1..MAX_DIAGNOSTIC_FUNCTION_LENGTH ||
            !DIAGNOSTIC_FUNCTION.matches(rawFunction) ||
            rawLine !in 0..MAX_DIAGNOSTIC_LINE_NUMBER
        ) {
            return null
        }
        val basename = DesktopLogStore.sanitizeForDisplay(rawFile)
            .replace('\\', '/').substringAfterLast('/')
            .takeIf { it.isNotBlank() && DIAGNOSTIC_BASENAME.matches(it) }
            ?: return null
        StackTraceElement("ozero.helper", rawFunction, basename, rawLine.toInt())
    }
}

private data class LinuxHelperEngineLog(
    val level: DesktopLogStore.Level,
    val component: String,
    val message: String,
)

private fun parseLinuxHelperEngineLogFrame(frame: JSONObject): LinuxHelperEngineLog? = runCatching {
    if (frame.keys().asSequence().toSet() != ENGINE_LOG_FIELDS ||
        frame.opt("event") != "engine_log" ||
        frame.opt("version") != 1
    ) {
        return null
    }
    val level = when (frame.opt("level")) {
        "WARN" -> DesktopLogStore.Level.WARN
        "ERROR" -> DesktopLogStore.Level.ERROR
        else -> return null
    }
    val component = frame.opt("component") as? String ?: return null
    if (!ENGINE_LOG_COMPONENT.matches(component)) return null
    val rawMessage = frame.opt("message") as? String ?: return null
    if (rawMessage.length !in 1..MAX_DIAGNOSTIC_MESSAGE_LENGTH) return null
    LinuxHelperEngineLog(
        level,
        component,
        DesktopLogStore.sanitizeForDisplay(rawMessage).take(MAX_DIAGNOSTIC_MESSAGE_LENGTH),
    )
}.getOrNull()

internal fun drainLinuxHelperDiagnostics(
    input: InputStream,
    recordFailure: (String, Throwable) -> Unit,
    recordEngineLog: (DesktopLogStore.Level, String, String) -> Unit = { _, _, _ -> },
) {
    try {
        while (true) {
            val line = readLinuxHelperDiagnosticLine(input) ?: return
            val frame = diagnosticFrame(line) ?: continue
            val engineLog = parseLinuxHelperEngineLogFrame(frame)
            if (engineLog != null) {
                runCatching { recordEngineLog(engineLog.level, engineLog.component, engineLog.message) }
                continue
            }
            val remoteFailure = parseLinuxHelperDiagnosticFrame(frame) ?: continue
            runCatching { recordFailure("Linux helper reported a failed operation", remoteFailure) }
        }
    } catch (readFailure: IOException) {
        runCatching {
            recordFailure(
                "Linux helper diagnostic stream failed",
                LinuxHelperBrokerException("Could not read Linux helper diagnostics", readFailure),
            )
        }
    }
}

private fun readLinuxHelperDiagnosticLine(input: InputStream): String? {
    val bytes = ByteArrayOutputStream()
    var oversized = false
    while (true) {
        val value = input.read()
        if (value < 0) {
            if (bytes.size() == 0 && !oversized) return null
            break
        }
        if (value == '\n'.code) break
        if (!oversized) {
            if (bytes.size() >= MAX_DIAGNOSTIC_FRAME_BYTES) oversized = true else bytes.write(value)
        }
    }
    if (oversized) return ""
    val data = bytes.toByteArray()
    val length = if (data.lastOrNull() == '\r'.code.toByte()) data.size - 1 else data.size
    return try {
        data.decodeToString(endIndex = length, throwOnInvalidSequence = true)
    } catch (_: java.nio.charset.CharacterCodingException) {
        ""
    }
}

private const val MAX_DIAGNOSTIC_FRAME_BYTES = 8_192
private const val MAX_DIAGNOSTIC_MESSAGE_LENGTH = 512
private val ENGINE_LOG_FIELDS = setOf("event", "version", "level", "component", "message")
private val ENGINE_LOG_COMPONENT = Regex("[A-Za-z0-9][A-Za-z0-9 _-]{0,47}")
private const val MAX_DIAGNOSTIC_STACK_FRAMES = 12
private const val MAX_DIAGNOSTIC_TYPE_LENGTH = 64
private const val MAX_DIAGNOSTIC_FILE_LENGTH = 160
private const val MAX_DIAGNOSTIC_FUNCTION_LENGTH = 96
private const val MAX_DIAGNOSTIC_LINE_NUMBER = 10_000_000L
private val DIAGNOSTIC_REQUIRED_FIELDS = setOf("event", "version", "operation", "type", "message", "stack")
private val DIAGNOSTIC_FIELDS = DIAGNOSTIC_REQUIRED_FIELDS + setOf("requestId", "mode")
private val DIAGNOSTIC_STACK_FIELDS = setOf("file", "line", "function")
private val DIAGNOSTIC_TYPE = Regex("[A-Za-z_][A-Za-z0-9_.]{0,63}")
private val DIAGNOSTIC_FUNCTION = Regex("[A-Za-z0-9_<>. -]{1,96}")
private val DIAGNOSTIC_BASENAME = Regex("[A-Za-z0-9_.-]{1,160}")
private val DIAGNOSTIC_REQUEST_ID =
    Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
private val DIAGNOSTIC_MODES = setOf(
    "startup-guard",
    "routes",
    "warp",
    "hev",
    "byedpi",
    "fptn-tun",
    "urnetwork-tun",
    "singbox-tun",
    "singbox-run",
    "warp-full-egress",
)
