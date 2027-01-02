package ru.ozero.desktop.engines.singbox

import java.io.InputStream
import org.json.JSONException
import org.json.JSONObject
import ru.ozero.desktop.settings.DesktopEngineOutputLogger
import ru.ozero.desktop.settings.DesktopLogStore

internal const val REALITY_VERIFICATION_FAILURE =
    "sing-box не смог подтвердить подлинность сервера REALITY. " +
        "Обновите подписку или проверьте имя сервера (SNI), открытый ключ и Short ID."

/** Only the owned SOCKS child can emit connection frames, exclusively into the private pipe. */
internal fun singboxConfigWithPrivateLogging(
    config: String,
    observeRoutes: Boolean = false,
    trace: SingboxRouteTrace? = null,
): String {
    val root = try {
        JSONObject(config)
    } catch (_: JSONException) {
        throw IllegalArgumentException("Invalid sing-box JSON")
    }
    requireCanonicalSingboxFields(root, "log")
    val level = when {
        !observeRoutes -> "warn"
        trace != null -> "trace"
        else -> "debug"
    }
    return root.put("log", JSONObject().put("level", level)).toString()
}

private val ansiColor = Regex("""\x1B\[[0-9;]*m""")
private val realityRejection = Regex(
    """\boutbound/vless\[[^\]\r\n]*]: (?:[^\r\n]*: )?reality verification failed$""",
    RegexOption.IGNORE_CASE,
)

internal fun stripSingboxColors(line: String): String = if ('\u001b' in line) ansiColor.replace(line, "") else line

private fun isTrafficLine(line: String): Boolean =
    line.startsWith("INFO") || line.startsWith("DEBUG") || line.startsWith("TRACE")

/** Accept only an explicit error from a VLESS outbound, never a generic TLS timeout or a cancelled probe. */
internal fun isSingboxRealityRejection(line: String): Boolean {
    val plain = stripSingboxColors(line).trim()
    return !isTrafficLine(plain) && realityRejection.containsMatchIn(plain)
}

/** No native text, including tags and endpoint addresses, reaches persistent storage. */
private fun safeSingboxDiagnostic(line: String): String? {
    val normalized = line.lowercase()
    return when {
        isSingboxRealityRejection(line) -> REALITY_VERIFICATION_FAILURE
        "context canceled" in normalized -> null
        "i/o timeout" in normalized -> "Истекло время ожидания сетевого ответа."
        "address already in use" in normalized -> "Локальный порт уже занят."
        "certificate" in normalized -> "Ошибка проверки сертификата."
        "connection refused" in normalized -> "Сервер отклонил соединение."
        "network is unreachable" in normalized -> "Сеть недоступна."
        "permission denied" in normalized -> "Недостаточно прав для операции."
        "error" in normalized || "fatal" in normalized -> "Ошибка процесса sing-box."
        "warn" in normalized -> "Предупреждение процесса sing-box."
        else -> null
    }
}

/** Preserve complete lines for in-memory startup checks and log each bounded category once per child. */
internal fun drainSingboxOutput(
    input: InputStream,
    onLine: (String) -> Unit,
    record: (String) -> Unit = { DesktopLogStore().append(DesktopLogStore.Level.WARN, "sing-box", it) },
): Thread {
    val recorded = mutableSetOf<String>()
    return DesktopEngineOutputLogger("sing-box").drainProtocol(input, onFinished = {}) { line ->
        val plain = stripSingboxColors(line).trim()
        onLine(plain)
        if (isTrafficLine(plain)) return@drainProtocol
        val diagnostic = safeSingboxDiagnostic(plain)
        if (diagnostic != null && recorded.add(diagnostic)) record(diagnostic)
    }
}
