package ru.ozero.desktop.engines.singbox

import java.io.InputStream
import org.json.JSONException
import org.json.JSONObject
import ru.ozero.desktop.settings.DesktopEngineOutputLogger
import ru.ozero.desktop.settings.DesktopLogStore

internal const val REALITY_VERIFICATION_FAILURE =
    "sing-box не смог подтвердить подлинность сервера REALITY. " +
        "Обновите подписку или проверьте имя сервера (SNI), открытый ключ и Short ID."

/** The run copy always emits warnings to the owned pipe. Imported log files must never receive raw traffic. */
internal fun singboxConfigWithPrivateLogging(config: String): String {
    val root = try {
        JSONObject(config)
    } catch (_: JSONException) {
        throw IllegalArgumentException("Invalid sing-box JSON")
    }
    requireCanonicalSingboxFields(root, "log")
    return root.put("log", JSONObject().put("level", "warn")).toString()
}

private val ansiColor = Regex("""\x1B\[[0-9;]*m""")
private val realityRejection = Regex(
    """\boutbound/vless\[[^\]\r\n]*]: (?:[^\r\n]*: )?reality verification failed$""",
    RegexOption.IGNORE_CASE,
)

/** Accept only an explicit error from a VLESS outbound, never a generic TLS timeout or a cancelled probe. */
internal fun isSingboxRealityRejection(line: String): Boolean =
    realityRejection.containsMatchIn(ansiColor.replace(line, "").trim())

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
        onLine(line)
        val diagnostic = safeSingboxDiagnostic(line)
        if (diagnostic != null && recorded.add(diagnostic)) record(diagnostic)
    }
}
