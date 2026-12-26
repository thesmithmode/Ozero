package ru.ozero.desktop.vpn.linux

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import org.json.JSONTokener
import ru.ozero.desktop.settings.DesktopConnectionDiagnostics
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.settings.startSelfParentBoundLinuxProcess

// Keep helper response reading independent of callbacks that may stop another lease.
internal fun observeLinuxHelperExit(
    exitSignal: CompletableFuture<Int>,
    action: (Int?, Throwable?) -> Unit,
) {
    if (exitSignal.isDone) {
        exitSignal.whenComplete { code, failure -> action(code, failure) }
    } else {
        exitSignal.whenCompleteAsync { code, failure -> action(code, failure) }
    }
}

internal data class LinuxHelperReady(
    val ready: String? = null,
    val pid: Long? = null,
    val port: Int? = null,
    val token: ByteArray? = null,
) {
    val isPlainReady: Boolean
        get() = ready == "READY" && pid == null && port == null && token == null

    override fun toString(): String {
        val tokenState = if (token == null) "null" else "[redacted]"
        return "LinuxHelperReady(ready=$ready, pid=$pid, port=$port, token=$tokenState)"
    }
}

internal object LinuxHelperRelayToken {
    const val ENCODED_SIZE = 43
    const val SIZE = 32

    fun decodeAndClear(encoded: ByteArray): ByteArray? {
        try {
            if (encoded.size != ENCODED_SIZE) return null
            val token = Base64.getUrlDecoder().decode(encoded)
            val canonical = Base64.getUrlEncoder().withoutPadding().encode(token)
            val valid = token.size == SIZE && canonical.contentEquals(encoded)
            canonical.fill(0)
            if (valid) return token
            token.fill(0)
            return null
        } catch (_: IllegalArgumentException) {
            return null
        } finally {
            encoded.fill(0)
        }
    }
}

internal class LinuxHelperSessionLease internal constructor(
    val leaseId: String,
    val ready: LinuxHelperReady,
    val exitSignal: CompletableFuture<Int>,
    private val stopAction: (Long) -> Unit,
) : AutoCloseable {
    private val stopped = AtomicBoolean(false)

    fun stop(timeoutMillis: Long = DEFAULT_STOP_TIMEOUT_MILLIS) {
        if (stopped.get()) return
        stopAction(timeoutMillis)
        stopped.set(true)
    }

    override fun close() = stop()

    private companion object {
        const val DEFAULT_STOP_TIMEOUT_MILLIS = 60_000L
    }
}

internal class LinuxHelperBrokerException(
    message: String,
    cause: Throwable? = null,
    val helperDidNotRun: Boolean = false,
    val discardBroker: Boolean = helperDidNotRun,
    val missingDependency: LinuxHelperDependency? = null,
    val errorCode: String? = null,
    val conflictInterface: String? = null,
    val conflictOwner: String? = null,
    val handoverManager: String? = null,
    val residualRule: LinuxResidualRoutingRule? = null,
) : IOException(message, cause)

private fun cancelledBeforeAuthorization() = LinuxHelperBrokerException(
    "Linux helper start was cancelled before authorization; no lease was created",
    CancellationException("Linux helper start was cancelled"),
    helperDidNotRun = true,
    discardBroker = false,
)

private fun checkStartCancellation(cancelRequested: AtomicBoolean?) {
    if (cancelRequested?.get() == true) throw cancelledBeforeAuthorization()
}

internal data class LinuxResidualRoutingRule(val family: Int, val priority: Long)

internal data class LinuxHelperFailureDetails(
    val errorCode: String,
    val conflictInterface: String?,
    val conflictOwner: String? = null,
    val handoverManager: String? = null,
    val residualRule: LinuxResidualRoutingRule? = null,
)

internal fun linuxHelperFailureDetails(failure: Throwable?): LinuxHelperFailureDetails? {
    val visited = mutableSetOf<Throwable>()
    var current = failure
    while (current != null && visited.add(current)) {
        val helperFailure = current as? LinuxHelperBrokerException
        if (helperFailure?.errorCode != null) {
            return LinuxHelperFailureDetails(
                helperFailure.errorCode,
                helperFailure.conflictInterface,
                helperFailure.conflictOwner,
                helperFailure.handoverManager,
                helperFailure.residualRule,
            )
        }
        current = current.cause
    }
    return null
}

internal enum class LinuxHelperDependency(
    private val packageName: String,
    val response: String,
    val installHint: String,
) {
    NETWORK_MANAGER(
        "network-manager",
        "nmcli is unavailable",
        "Для передачи управления VPN нужен NetworkManager. Установите пакет: sudo apt install network-manager.",
    ),
    DNS_RESOLVER(
        "systemd-resolved",
        "resolvectl is unavailable",
        "Для безопасной маршрутизации DNS VPN нужен systemd-resolved и /usr/bin/resolvectl. " +
            "В Debian/Ubuntu установите пакет sudo apt install systemd-resolved, затем включите службу " +
            "командой sudo systemctl enable --now systemd-resolved и повторите подключение. " +
            "Ozero не переключает системный резолвер. Если systemd-resolved не используется " +
            "(dnsmasq или собственный resolv.conf), Ozero направит DNS в туннель правилом nftables.",
    ),
    NFTABLES(
        "nftables",
        "nft is unavailable",
        "Без systemd-resolved Ozero направляет DNS в туннель правилом nftables и не меняет /etc/resolv.conf. " +
            "Установите пакет: sudo apt install nftables, затем повторите подключение.",
    ),
    IPROUTE2(
        "iproute2",
        "iproute2 is unavailable",
        "Для настройки сетевых маршрутов нужна утилита ip из пакета iproute2. Установите пакет: sudo apt install iproute2.",
    );

    companion object {
        fun fromResponse(message: String): LinuxHelperDependency? = entries.firstOrNull { it.response == message }

        fun fromCode(code: String, params: JSONObject): LinuxHelperDependency? {
            if (code != "DEPENDENCY_MISSING" || params.keys().asSequence().toSet() != setOf("dependency")) {
                return null
            }
            val dependency = params.opt("dependency")
            return entries.firstOrNull { it.packageName == dependency }
        }
    }
}

// These codes describe the local pkexec process. They are never accepted from helper frames.
private const val POLKIT_CANCELLED = "POLKIT_CANCELLED"
private const val POLKIT_FAILED = "POLKIT_FAILED"
private const val AUTH_AGENT_DISPLAY_UNAVAILABLE = "AUTH_AGENT_DISPLAY_UNAVAILABLE"
private const val AUTH_AGENT_REGISTRATION_FAILED = "AUTH_AGENT_REGISTRATION_FAILED"
private const val AUTH_AGENT_SECURITY_FAILED = "AUTH_AGENT_SECURITY_FAILED"
private const val AUTH_AGENT_LAUNCH_FAILED = "AUTH_AGENT_LAUNCH_FAILED"
private const val AUTH_AGENT_REQUEST_REJECTED = "AUTH_AGENT_REQUEST_REJECTED"
private const val AUTH_AGENT_NO_PROMPT = "AUTH_AGENT_NO_PROMPT"
private const val AUTH_AGENT_AUTHENTICATION_FAILED = "AUTH_AGENT_AUTHENTICATION_FAILED"

// Local launcher results only. These must never be accepted in helper response frames.
internal val linuxLocalAuthorizationErrorCodes = setOf(
    POLKIT_CANCELLED, POLKIT_FAILED, AUTH_AGENT_DISPLAY_UNAVAILABLE, AUTH_AGENT_REGISTRATION_FAILED,
    AUTH_AGENT_SECURITY_FAILED, AUTH_AGENT_LAUNCH_FAILED, AUTH_AGENT_REQUEST_REJECTED,
    AUTH_AGENT_NO_PROMPT, AUTH_AGENT_AUTHENTICATION_FAILED,
)

private fun localAuthorizationFailureText(code: String): String = when (code) {
    AUTH_AGENT_DISPLAY_UNAVAILABLE ->
        "Не удалось открыть окно авторизации Ozero. Проверьте графический сеанс и установку Ozero."
    AUTH_AGENT_REGISTRATION_FAILED ->
        "Не удалось зарегистрировать агент авторизации Ozero в Polkit. " +
            "Проверьте службу Polkit и графический сеанс."
    AUTH_AGENT_SECURITY_FAILED ->
        "Не удалось безопасно запустить окно авторизации Ozero. Проверьте установку приложения."
    AUTH_AGENT_LAUNCH_FAILED ->
        "Не удалось запустить системный запрос авторизации Ozero. Проверьте установку pkexec."
    AUTH_AGENT_REQUEST_REJECTED ->
        "Ozero не смог подтвердить принадлежность запроса Polkit своему системному помощнику. " +
            "Проверьте версию приложения и службы Polkit."
    AUTH_AGENT_NO_PROMPT ->
        "Polkit не смог открыть запрос пароля администратора. Запустите Ozero из меню " +
            "в активном графическом сеансе и проверьте журнал Polkit."
    AUTH_AGENT_AUTHENTICATION_FAILED ->
        "Polkit не подтвердил авторизацию администратора. Проверьте пароль и выбранную учётную запись, " +
            "затем повторите подключение."
    POLKIT_CANCELLED -> "Запрос Polkit отменён. Для подключения повторите попытку и подтвердите запрос администратора."
    POLKIT_FAILED ->
        "Не удалось получить разрешение Polkit. Проверьте, установлен ли pkexec и запущен ли агент " +
            "аутентификации Polkit, затем повторите подключение."
    else -> error("Unsupported local authorization error")
}

internal fun linuxHelperFailureText(code: String, params: JSONObject): String = when (code) {
    in linuxLocalAuthorizationErrorCodes -> localAuthorizationFailureText(code)
    "START_CANCELLED" -> "Подключение отменено."
    "ROUTE_CONFLICT" -> routeConflictFailureText(params)
    "RESOLVER_UNAVAILABLE" ->
        "Не удалось проверить состояние DNS для VPN. Проверьте состояние systemd-resolved " +
            "командой systemctl status systemd-resolved и журнал Ozero, затем повторите подключение. " +
            "Ozero не переключал системный резолвер."
    "RESOLVER_ACCESS_DENIED" ->
        "systemd-resolved отказал в доступе к DNS через D-Bus. Проверьте права службы и журнал."
    "ROUTING_POLICY_UNVERIFIED" -> residualRoutingFailureText(params)
    "TUN_UNAVAILABLE" ->
        "Устройство Linux TUN недоступно или не разрешает чтение и запись. Проверьте поддержку TUN в системе и повторите подключение."
    "FPTN_TUN_ADDRESS_CONFLICT" ->
        "Фиксированные адреса FPTN пересекаются с другой локальной сетью. " +
            "Подключение отменено, существующая сеть не изменена."
    "TOOL_UNSUPPORTED" ->
        "Установленная версия iproute2 не поддерживает нужную сетевую операцию. " +
            "Обновите пакет iproute2 и повторите подключение."
    "WORKER_START_FAILED" -> "Системный помощник не смог запустить операцию. Проверьте журнал и повторите подключение."
    "SYSTEM_DIRECTORY_UNAVAILABLE", "SYSTEM_COMPONENT_UNAVAILABLE" ->
        "Системному помощнику недоступен необходимый компонент системы. Проверьте установку и права доступа."
    "SYSTEM_COMPONENT_UNTRUSTED" ->
        "Системный помощник обнаружил небезопасные права системного компонента. Проверьте владельца и права доступа."
    "STATE_UNAVAILABLE" ->
        "Системный помощник не может прочитать или сохранить состояние маршрутизации. Проверьте системный журнал и права доступа."
    "ROUTES_UNAVAILABLE" -> "Не удалось проверить таблицу маршрутов. Проверьте iproute2 и системный журнал."
    "DNS_SETUP_FAILED" ->
        "Не удалось настроить или проверить DNS через VPN. Проверьте настройки DNS и системный журнал."
    "ROUTE_TABLE_IN_USE" -> "Таблица маршрутов Ozero уже занята. Проверьте активные VPN-подключения."
    "PORT_IN_USE" -> "Порт ByeDPI уже занят. Закройте приложение, использующее этот порт, и повторите попытку."
    "SESSION_ACTIVE" -> "Уже активно другое подключение Ozero. Отключите его и повторите попытку."
    else -> linuxHelperFailureTextTail(code, params)
}

private fun linuxHelperFailureTextTail(code: String, params: JSONObject): String = when (code) {
    "STALE_SESSION" ->
        "Остался интерфейс или процесс прошлого подключения Ozero. Подождите несколько секунд и повторите; " +
            "если не помогло, перезапустите приложение."
    "INSTALLATION_INVALID" ->
        "Файлы Ozero в /usr/libexec/ozero повреждены или имеют небезопасные права. " +
            "Переустановите пакет: sudo apt install --reinstall ozero."
    "WARP_HANDSHAKE_TIMEOUT" ->
        "Не подтверждено рукопожатие с заданным peer WARP. Причина не установлена: " +
            "проверьте выбранный профиль, endpoint и доступность UDP в текущей сети."
    "ENGINE_START_FAILED" -> {
        val engine = HELPER_ENGINE_NAMES[params.optString("engine")] ?: "туннель"
        "Не удалось запустить $engine. Подробности ошибки записаны в журнал."
    }
    "VPN_HANDOVER_FAILED" ->
        "Не удалось временно отключить или вернуть другой VPN. Проверьте его состояние в NetworkManager " +
            "или systemd; подробности — в журнале."
    "ROUTE_SETUP_FAILED" -> "Не удалось настроить сетевые маршруты VPN. Подробности ошибки записаны в журнал."
    "DNS_REDIRECT_FAILED" ->
        "Не удалось направить DNS в туннель правилом nftables. Проверьте, что пакет nftables установлен " +
            "и модули nf_tables загружены; подробности — в журнале."
    "DNS_REVERSE_MAPPING_INVALID" ->
        "Сетевой помощник не принял настройки сопоставления DNS. Обновите Ozero и повторите попытку."
    "DEPENDENCY_MISSING" -> LinuxHelperDependency.fromCode(code, params)?.installHint
        ?: "Не найдена системная зависимость для настройки VPN. Проверьте журнал."
    else -> "Сетевой помощник не смог выполнить операцию. Проверьте журнал и повторите попытку."
}

internal data class LinuxConflictingVpnProduct(val name: String, val disconnectHint: String)

private data class LinuxVpnProductPattern(
    val owners: Set<String>,
    val interfacePrefixes: List<String>,
    val product: LinuxConflictingVpnProduct,
)

private val LINUX_VPN_PRODUCTS = listOf(
    LinuxVpnProductPattern(
        setOf("tailscaled", "tailscale"),
        listOf("tailscale"),
        LinuxConflictingVpnProduct(
            "Tailscale",
            "Отключите exit node (tailscale set --exit-node=) или выполните tailscale down",
        ),
    ),
    LinuxVpnProductPattern(
        setOf("warp-svc"),
        listOf("CloudflareWARP"),
        LinuxConflictingVpnProduct("Cloudflare WARP", "Выполните warp-cli disconnect"),
    ),
    LinuxVpnProductPattern(
        setOf("mullvad-daemon"),
        listOf("wg0-mullvad"),
        LinuxConflictingVpnProduct("Mullvad", "Выполните mullvad disconnect"),
    ),
    LinuxVpnProductPattern(
        setOf("nordvpnd"),
        listOf("nordlynx"),
        LinuxConflictingVpnProduct("NordVPN", "Выполните nordvpn disconnect"),
    ),
    LinuxVpnProductPattern(
        setOf("karing", "karingservice"),
        emptyList(),
        LinuxConflictingVpnProduct("Karing", "Отключите VPN в Karing"),
    ),
    LinuxVpnProductPattern(
        setOf("hiddify", "hiddifycli", "hiddifycore", "hiddify-core"),
        emptyList(),
        LinuxConflictingVpnProduct("Hiddify", "Отключите VPN в Hiddify"),
    ),
    LinuxVpnProductPattern(
        setOf("nekoray", "nekobox", "nekobox_core", "nekoray_core"),
        emptyList(),
        LinuxConflictingVpnProduct("NekoRay/NekoBox", "Выключите режим TUN в NekoRay/NekoBox"),
    ),
    LinuxVpnProductPattern(
        setOf("mihomo", "clash", "clash-meta", "verge-mihomo", "clash-verge"),
        listOf("Mihomo", "Meta"),
        LinuxConflictingVpnProduct("Clash/Mihomo", "Выключите режим TUN в клиенте Clash/Mihomo"),
    ),
    LinuxVpnProductPattern(
        setOf("sing-box"),
        emptyList(),
        LinuxConflictingVpnProduct("sing-box", "Остановите сторонний sing-box с TUN"),
    ),
    LinuxVpnProductPattern(
        setOf("xray", "v2ray", "v2rayn"),
        emptyList(),
        LinuxConflictingVpnProduct("Xray/V2Ray", "Остановите сторонний Xray/V2Ray с TUN"),
    ),
    LinuxVpnProductPattern(
        setOf("amneziavpn", "amneziavpn-service", "amneziawg", "amneziawg-go"),
        emptyList(),
        LinuxConflictingVpnProduct("AmneziaVPN", "Отключите VPN в AmneziaVPN"),
    ),
    LinuxVpnProductPattern(
        setOf("openvpn"),
        emptyList(),
        LinuxConflictingVpnProduct("OpenVPN", "Отключите OpenVPN в NetworkManager или остановите службу openvpn"),
    ),
    LinuxVpnProductPattern(
        setOf("wireguard", "wireguard-go"),
        listOf("wg"),
        LinuxConflictingVpnProduct(
            "WireGuard",
            "Выполните sudo wg-quick down <интерфейс> или отключите его в NetworkManager",
        ),
    ),
    LinuxVpnProductPattern(
        setOf("zerotier-one"),
        listOf("zt"),
        LinuxConflictingVpnProduct("ZeroTier", "Отключите маршрут по умолчанию в ZeroTier (allowDefault=0)"),
    ),
)

/** Names a third-party VPN from the helper's interface and owner process so the user knows what to switch off. */
internal fun linuxConflictingVpnProduct(interfaceName: String?, owner: String?): LinuxConflictingVpnProduct? {
    val ownerName = owner?.substringBefore(' ')?.lowercase()
    LINUX_VPN_PRODUCTS.firstOrNull { ownerName != null && ownerName in it.owners }?.let { return it.product }
    if (interfaceName == null) return null
    return LINUX_VPN_PRODUCTS.firstOrNull { pattern ->
        pattern.interfacePrefixes.any { interfaceName.startsWith(it) }
    }?.product
}

private fun routeConflictFailureText(params: JSONObject): String {
    val interfaceName = params.optString("interface").takeIf { it.isNotBlank() }
    val owner = params.optString("owner").takeIf { it.isNotBlank() }
    val product = linuxConflictingVpnProduct(interfaceName, owner)
    val conflict = buildString {
        append("Обнаружен конфликт маршрутизации")
        if (product != null) append(" с VPN ${product.name}")
        if (interfaceName != null) append(" через интерфейс $interfaceName")
        if (owner != null) append(" (владелец: $owner)")
        append(".")
    }
    if (product == null) {
        val inspectInterface = interfaceName?.let {
            " Если интерфейс незнаком, проверьте его командой `ip link show dev $it` и отключите VPN " +
                "в приложении или службе, которая его создала."
        }.orEmpty()
        return "$conflict Отключите этот VPN в его приложении или NetworkManager и повторите подключение." +
            "$inspectInterface Ozero оставил его маршруты без изменений."
    }
    return "$conflict ${product.disconnectHint} и повторите подключение. " +
        "Ozero не отключает чужие VPN без вашего согласия и оставил его маршруты без изменений."
}

internal fun linuxHelperInstallHint(failure: Throwable): String? {
    val visited = mutableSetOf<Throwable>()
    var cause: Throwable? = failure
    while (cause != null && visited.add(cause)) {
        if (cause is LinuxHelperBrokerException) {
            cause.missingDependency?.let { return it.installHint }
            when (val code = cause.errorCode) {
                POLKIT_CANCELLED, POLKIT_FAILED, AUTH_AGENT_DISPLAY_UNAVAILABLE, AUTH_AGENT_REGISTRATION_FAILED,
                AUTH_AGENT_SECURITY_FAILED, AUTH_AGENT_LAUNCH_FAILED, AUTH_AGENT_REQUEST_REJECTED,
                AUTH_AGENT_NO_PROMPT, AUTH_AGENT_AUTHENTICATION_FAILED,
                "RESOLVER_UNAVAILABLE", "RESOLVER_ACCESS_DENIED", "FPTN_TUN_ADDRESS_CONFLICT" ->
                    return linuxHelperFailureText(code, JSONObject())
            }
        }
        cause = cause.cause
    }
    return null
}

private fun parseHelperFrame(line: String): JSONObject {
    require('\u0000' !in line)
    val parser = JSONTokener(line)
    val frame = JSONObject(parser)
    require(parser.nextClean() == '\u0000')
    return frame
}

private fun JSONObject.integer(key: String): Long? = when (val value = opt(key)) {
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

private val HELPER_ERROR_CODES = setOf(
    "START_CANCELLED", "ROUTE_CONFLICT", "PORT_IN_USE", "DEPENDENCY_MISSING", "HELPER_FAILED",
    "RESOLVER_UNAVAILABLE", "RESOLVER_ACCESS_DENIED", "ROUTING_POLICY_UNVERIFIED", "TUN_UNAVAILABLE",
    "FPTN_TUN_ADDRESS_CONFLICT",
    "TOOL_UNSUPPORTED", "WORKER_START_FAILED", "SYSTEM_DIRECTORY_UNAVAILABLE", "SYSTEM_COMPONENT_UNAVAILABLE",
    "SYSTEM_COMPONENT_UNTRUSTED", "STATE_UNAVAILABLE", "ROUTES_UNAVAILABLE", "ROUTE_TABLE_IN_USE",
    "SESSION_ACTIVE", "STALE_SESSION", "INSTALLATION_INVALID", "WARP_HANDSHAKE_TIMEOUT", "ENGINE_START_FAILED",
    "VPN_HANDOVER_FAILED", "ROUTE_SETUP_FAILED", "DNS_REDIRECT_FAILED", "DNS_SETUP_FAILED",
    "DNS_REVERSE_MAPPING_INVALID",
)

private val HELPER_ENGINE_NAMES = mapOf(
    "warp" to "WARP (AmneziaWG)",
    "sing-box" to "sing-box",
    "hev" to "HEV-туннель",
    "byedpi" to "ByeDPI",
    "tunnel" to "туннель",
)

private fun residualRoutingRule(params: JSONObject): LinuxResidualRoutingRule? {
    if (params.keys().asSequence().toSet() != setOf("family", "priority")) return null
    val family = when (val value = params.opt("family")) {
        is Int -> value.toLong()
        is Long -> value
        else -> return null
    }
    val priority = when (val value = params.opt("priority")) {
        is Int -> value.toLong()
        is Long -> value
        else -> return null
    }
    if (family !in listOf(4L, 6L) || priority !in 0..0xFFFFFFFFL) return null
    return LinuxResidualRoutingRule(family.toInt(), priority)
}

private fun residualRoutingFailureText(params: JSONObject): String {
    val rule = residualRoutingRule(params)
    val detail = rule?.let { "IPv${it.family}, приоритет ${it.priority}. " }.orEmpty()
    return "Обнаружено раннее правило маршрутизации без подтверждённого активного VPN. " +
        detail + "Проверьте правила, оставленные предыдущим VPN, и повторите. Ozero их не менял."
}

private fun hasSafeErrorParams(code: String, params: JSONObject): Boolean = when (code) {
    "ROUTING_POLICY_UNVERIFIED" -> params.length() == 0 || residualRoutingRule(params) != null
    "ROUTE_CONFLICT" -> params.length() == 0 ||
        run {
            val keys = params.keys().asSequence().toSet()
            val interfaceName = params.optString("interface")
            val owner = params.optString("owner")
            val manager = params.optString("handoverManager")
            keys.contains("interface") &&
                interfaceName.matches(Regex("[A-Za-z0-9_.-]{1,15}")) &&
                ("owner" !in keys || owner.matches(Regex("[A-Za-z0-9_.-]{1,128}"))) &&
                (
                    "handoverManager" !in keys ||
                        manager in setOf("network-manager", "systemd-openvpn", "systemd-wg-quick", "systemd-awg-quick")
                    ) &&
                keys.all { it in setOf("interface", "owner", "handoverManager") && params.opt(it) is String }
        }
    "PORT_IN_USE" -> params.keys().asSequence().toSet() == setOf("engine") &&
        params.optString("engine") == "byedpi"
    "DEPENDENCY_MISSING" -> LinuxHelperDependency.fromCode(code, params) != null
    "TOOL_UNSUPPORTED" -> params.keys().asSequence().toSet() == setOf("tool") &&
        params.optString("tool") == "iproute2"
    "ENGINE_START_FAILED" -> params.keys().asSequence().toSet() == setOf("engine") &&
        params.optString("engine") in HELPER_ENGINE_NAMES
    else -> params.length() == 0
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

internal class LinuxHelperSessionBrokerClient(
    private val launchBroker: () -> Process,
    private val expectedUid: () -> Long = { currentLinuxUid() },
    private val authorizationTimeoutMillis: Long = 120_000,
    private val startupTimeoutMillis: Long = 15_000,
    private val defaultRequestTimeoutMillis: Long = 120_000,
    private val shutdownTimeoutMillis: Long = 60_000,
    private val diagnosticLogger: (String, Throwable) -> Unit = { _, _ -> },
    private val engineLogLogger: (DesktopLogStore.Level, String, String) -> Unit = { _, _, _ -> },
    private val recoverOrphanedLease: ((String, Long) -> Unit)? = null,
    private val onLeaseStopped: ((String) -> Unit)? = null,
    private val onLeaseYielded: ((String) -> Unit)? = null,
    private val requestNanoTime: () -> Long = System::nanoTime,
    private val onBrokerFailure: ((Boolean) -> Unit)? = null,
) : AutoCloseable {
    private class LeaseState(val mode: String) {
        val exitSignal = CompletableFuture<Int>()
        var stopFuture: CompletableFuture<Unit>? = null
        var stopped = false
        var startPending = true
        var startRequestSent = false
        var classifierQuiesceRequested = false
        val cancelledBeforeRequest = CompletableFuture<Unit>()
        var cancellationFailure: LinuxHelperBrokerException? = null
    }

    private data class Response(val requestId: String, val result: JSONObject)

    private data class PendingStartCancellation(
        val accepted: Boolean = false,
        val leasesToStop: List<String> = emptyList(),
        val startupFailure: LinuxHelperBrokerException? = null,
    )

    private val stateLock = Any()
    private val writeLock = Any()
    private val processLock = Any()
    private val pending = ConcurrentHashMap<String, CompletableFuture<Response>>()
    private val leases = ConcurrentHashMap<String, LeaseState>()
    private val yieldingLeases = ConcurrentHashMap.newKeySet<String>()

    fun markYieldForActiveLeases() {
        synchronized(stateLock) {
            leases.forEach { (id, state) ->
                if (!state.startPending && !state.stopped && yieldingLeases.add(id)) {
                    onLeaseYielded?.invoke(id)
                }
            }
        }
    }

    private val authorizationReady = CompletableFuture<Unit>()
    private val ready = CompletableFuture<Unit>()
    private val closed = AtomicBoolean(false)
    private val unreadyTerminationStarted = AtomicBoolean(false)
    private val shutdownSignalStarted = AtomicBoolean(false)
    private val failure = AtomicReference<Throwable?>()
    private val loggedFailures = ConcurrentHashMap.newKeySet<Throwable>()

    @Volatile
    private var process: Process? = null
    private var launchAttempted = false
    private val launchFinished = CompletableFuture<Unit>()

    @Volatile
    private var cleanupCompleted = false

    private var closeCompleted = false

    @Volatile
    private var authorizationReceived = false

    @Volatile
    private var readyReceived = false

    init {
        require(
            authorizationTimeoutMillis > 0 &&
                startupTimeoutMillis > 0 &&
                defaultRequestTimeoutMillis > 0 &&
                shutdownTimeoutMillis > 0,
        )
    }

    fun karingPreflight(): JSONObject =
        request("karing-preflight", UUID.randomUUID().toString(), null, defaultRequestTimeoutMillis)

    fun inspectPolicyDns(leaseId: String, timeoutMillis: Long): JSONObject {
        validateLinuxHelperLeaseId(leaseId)
        val owned = synchronized(stateLock) {
            checkAvailable()
            val state = checkNotNull(leases[leaseId])
            check(state.mode == "singbox-tun" && !state.startPending && !state.stopped && state.stopFuture == null)
            state
        }
        return request("inspect-policy-dns", leaseId, null, timeoutMillis, owned)
    }

    fun start(
        leaseId: String,
        payload: JSONObject,
        timeoutMillis: Long = defaultRequestTimeoutMillis,
        onCleanupFailed: (String) -> Unit = {},
    ): LinuxHelperSessionLease = startCancellable(leaseId, payload, timeoutMillis, null, onCleanupFailed)

    fun startCancellable(
        leaseId: String,
        payload: JSONObject,
        timeoutMillis: Long,
        cancelRequested: AtomicBoolean?,
        onCleanupFailed: (String) -> Unit,
    ): LinuxHelperSessionLease {
        validateLinuxHelperLeaseId(leaseId)
        require(timeoutMillis > 0)
        val leaseState = LeaseState(payload.optString("mode"))
        synchronized(stateLock) {
            // A cancellation before registration sees no lease. Later cancellations use the
            // same lock in markPendingStartsCancelled and will see the registered start.
            checkStartCancellation(cancelRequested)
            checkAvailable()
            require(leases.putIfAbsent(leaseId, leaseState) == null) { "Linux helper lease is already registered" }
        }

        // Keep preparation cancellable, but never start a helper to roll back an unsent payload.
        val prepared = runCatching { JSONObject(payload.toString()) }.onFailure {
            if (leases.remove(leaseId, leaseState)) notifyLeaseStopped(leaseId)
        }.getOrThrow()
        try {
            val result = request("start", leaseId, prepared, timeoutMillis, leaseState)
            val metadata = parseReady(result)
            synchronized(stateLock) { leaseState.startPending = false }
            if (leaseState.exitSignal.isDone) {
                throw LinuxHelperBrokerException("Linux helper lease exited during startup")
            }
            return LinuxHelperSessionLease(
                leaseId = leaseId,
                ready = metadata,
                exitSignal = leaseState.exitSignal,
                stopAction = { stop(leaseId, it) },
            )
        } catch (startFailure: Throwable) {
            var cleanupFailed = false
            if (startFailure !is LinuxHelperBrokerException || !startFailure.helperDidNotRun) {
                runCatching { stop(leaseId, CLEANUP_TIMEOUT_MILLIS) }
                    .onFailure {
                        cleanupFailed = true
                        if (it !== startFailure) startFailure.addSuppressed(it)
                    }
            }
            if (cleanupFailed) {
                // start() cannot return a lease on failure. Preserve a retry path for its owner.
                runCatching { onCleanupFailed(leaseId) }.onFailure {
                    if (it !== startFailure) startFailure.addSuppressed(it)
                }
            } else {
                leases.remove(leaseId, leaseState)
            }
            synchronized(stateLock) {
                if (!leaseState.stopped && !cleanupFailed) leaseState.exitSignal.completeExceptionally(startFailure)
            }
            throw startFailure
        }
    }

    /** Re-arm the same owned classifier lease without releasing its protection on a failed attempt. */
    fun restartClassifier(leaseId: String, timeoutMillis: Long): LinuxHelperSessionLease {
        validateLinuxHelperLeaseId(leaseId)
        require(timeoutMillis > 0)
        val replacement = synchronized(stateLock) {
            checkAvailable()
            val previous = checkNotNull(leases[leaseId])
            require(
                previous.mode == "singbox-run" &&
                    previous.exitSignal.isDone &&
                    !previous.classifierQuiesceRequested &&
                    !previous.stopped &&
                    !previous.startPending &&
                    previous.stopFuture == null
            ) {
                "Only an exited owned Linux classifier can be restarted"
            }
            LeaseState(previous.mode).also { leases[leaseId] = it }
        }
        try {
            val metadata = parseReady(request("restart-singbox", leaseId, null, timeoutMillis, replacement))
            synchronized(stateLock) { replacement.startPending = false }
            check(!replacement.exitSignal.isDone) { "The recovered classifier exited during startup" }
            return LinuxHelperSessionLease(leaseId, metadata, replacement.exitSignal) { stop(leaseId, it) }
        } catch (restartFailure: Throwable) {
            synchronized(stateLock) { replacement.startPending = false }
            // Never call Stop to roll back a failed restart. The exact same helper
            // still owns the classifier slot and protected route/device leases.
            replacement.exitSignal.completeExceptionally(restartFailure)
            throw restartFailure
        }
    }

    /** Terminally stop the exact owned classifier while retaining its route and device leases. */
    fun quiesceClassifier(leaseId: String, timeoutMillis: Long) {
        validateLinuxHelperLeaseId(leaseId)
        require(timeoutMillis > 0)
        val owned = synchronized(stateLock) {
            checkAvailable()
            val previous = leases[leaseId] ?: error("The owned Linux classifier is unavailable")
            val ownedClassifier = previous.mode == "singbox-run" && !previous.stopped
            val settled = !previous.startPending && previous.stopFuture == null
            require(ownedClassifier && settled) { "Only the owned Linux policy classifier can be quiesced" }
            // Even a lost response must not permit restarting a dead target's
            // classifier. Explicit Stop still owns complete cleanup.
            previous.classifierQuiesceRequested = true
            previous
        }
        val reply = request("quiesce-singbox", leaseId, null, timeoutMillis, owned)
        val code = reply.opt("exitCode")
        require(reply.length() == 1 && code is Int && code in -255..255) {
            "The classifier exit response is invalid"
        }
        if (!owned.exitSignal.complete(code) && !owned.exitSignal.isCompletedExceptionally) {
            // A failed restart may have completed the signal without a real
            // exit status. The exact retained lease reply establishes that
            // status now; only a previous confirmed status can contradict it.
            require(owned.exitSignal.getNow(null) == code) { "The classifier exit identity changed" }
        }
    }

    fun stop(leaseId: String, timeoutMillis: Long = defaultRequestTimeoutMillis) {
        validateLinuxHelperLeaseId(leaseId)
        require(timeoutMillis > 0)
        val stopState = synchronized(stateLock) {
            val leaseState = leases[leaseId] ?: return@synchronized null
            if (leaseState.stopped) return
            val existing = leaseState.stopFuture
            if (existing != null) return@synchronized Triple(leaseState, existing, false)
            val created = CompletableFuture<Unit>()
            leaseState.stopFuture = created
            Triple(leaseState, created, true)
        }
        if (stopState == null) {
            failure.get()?.let { brokerFailure ->
                // Authorization/startup failures before READY cannot have created this lease.
                // Do not launch a replacement privileged helper just to stop a nonexistent lease.
                if ((brokerFailure as? LinuxHelperBrokerException)?.helperDidNotRun != true) {
                    recoverOrphanedLease?.invoke(leaseId, timeoutMillis) ?: throw brokerFailure
                }
            }
            return
        }
        val (leaseState, stopFuture, owner) = stopState
        if (!owner) {
            await(stopFuture, timeoutMillis, "Linux helper lease stop")
            return
        }

        try {
            val yieldPayload = if (leaseId in yieldingLeases) JSONObject().put("yieldToOtherVpn", true) else null
            request("stop", leaseId, yieldPayload, timeoutMillis)
            completeLeaseStop(leaseId, leaseState, stopFuture)
        } catch (stopFailure: Throwable) {
            if (recoverAfterStopFailure(leaseId, timeoutMillis, leaseState, stopFuture, stopFailure)) return
            synchronized(stateLock) {
                if (leaseState.stopFuture === stopFuture) leaseState.stopFuture = null
            }
            stopFuture.completeExceptionally(stopFailure)
            throw stopFailure
        }
    }

    private fun recoverAfterStopFailure(
        leaseId: String,
        timeoutMillis: Long,
        leaseState: LeaseState,
        stopFuture: CompletableFuture<Unit>,
        stopFailure: Throwable,
    ): Boolean {
        val recovery = recoverOrphanedLease
        if (failure.get() == null || recovery == null) return false
        return try {
            recovery(leaseId, timeoutMillis)
            completeLeaseStop(leaseId, leaseState, stopFuture)
            true
        } catch (recoveryFailure: Throwable) {
            if (recoveryFailure !== stopFailure) stopFailure.addSuppressed(recoveryFailure)
            false
        }
    }

    private fun completeLeaseStop(leaseId: String, leaseState: LeaseState, stopFuture: CompletableFuture<Unit>) {
        synchronized(stateLock) {
            leaseState.stopped = true
            yieldingLeases.remove(leaseId)
            // A failed broker cannot accept new leases. Keep the stopped state so a racing
            // caller cannot start another privileged recovery for this lease.
            if (failure.get() == null) leases.remove(leaseId, leaseState)
        }
        notifyLeaseStopped(leaseId)
        stopFuture.complete(Unit)
        // Completion can synchronously close another lease. Never run callbacks under stateLock.
        leaseState.exitSignal.complete(0)
    }

    private fun notifyLeaseStopped(leaseId: String) {
        runCatching { onLeaseStopped?.invoke(leaseId) }
    }

    internal fun stopOrphanedLease(
        leaseId: String,
        timeoutMillis: Long = defaultRequestTimeoutMillis,
        yieldToOtherVpn: Boolean = false,
    ) {
        validateLinuxHelperLeaseId(leaseId)
        val payload = if (yieldToOtherVpn) JSONObject().put("yieldToOtherVpn", true) else null
        request("stop", leaseId, payload, timeoutMillis)
    }

    fun cancelPendingStarts(modes: Set<String>, timeoutMillis: Long = defaultRequestTimeoutMillis): Boolean {
        val cancellation = markPendingStartsCancelled(modes, timeoutMillis)
        if (!cancellation.accepted) return false
        finishPendingStartCancellation(cancellation, timeoutMillis)
        return true
    }

    fun cancelPendingStartsAsync(modes: Set<String>, timeoutMillis: Long = defaultRequestTimeoutMillis): Boolean {
        val cancellation = markPendingStartsCancelled(modes, timeoutMillis)
        if (!cancellation.accepted) return false
        if (cancellation.startupFailure == null && cancellation.leasesToStop.isEmpty()) return true
        Thread(
            { finishPendingStartCancellation(cancellation, timeoutMillis) },
            "ozero-linux-helper-broker-cancel",
        ).apply {
            isDaemon = true
            start()
        }
        return true
    }

    private fun markPendingStartsCancelled(modes: Set<String>, timeoutMillis: Long): PendingStartCancellation {
        require(modes.isNotEmpty())
        require(timeoutMillis > 0)
        var signalsToComplete: List<LeaseState> = emptyList()
        val cancellation = synchronized(stateLock) {
            val candidates = leases.entries.filter { (_, state) ->
                state.startPending && state.mode in modes && !state.stopped && state.cancellationFailure == null
            }
            if (candidates.isEmpty()) return PendingStartCancellation()

            val cancelledBeforeRequest = mutableListOf<LeaseState>()
            val leasesToStop = mutableListOf<String>()
            candidates.forEach { (leaseId, state) ->
                if (state.startRequestSent) {
                    leasesToStop += leaseId
                } else {
                    state.cancellationFailure = cancelledBeforeAuthorization()
                    cancelledBeforeRequest += state
                }
            }

            val anotherUncancelledStartIsWaiting = leases.values.any { state ->
                state.startPending && !state.startRequestSent && !state.stopped && state.cancellationFailure == null
            }
            val shouldAbortStartup =
                !readyReceived &&
                    cancelledBeforeRequest.isNotEmpty() &&
                    !anotherUncancelledStartIsWaiting
            val startupFailure = if (shouldAbortStartup) {
                val original = requireNotNull(cancelledBeforeRequest.first().cancellationFailure)
                LinuxHelperBrokerException(
                    original.message ?: "Linux helper start was cancelled before authorization",
                    original.cause,
                    helperDidNotRun = true,
                    discardBroker = true,
                ).also { failure -> cancelledBeforeRequest.forEach { it.cancellationFailure = failure } }
            } else {
                null
            }
            val claimedStartupFailure = startupFailure?.takeIf { failure.compareAndSet(null, it) }
            if (claimedStartupFailure == null) signalsToComplete = cancelledBeforeRequest
            PendingStartCancellation(
                accepted = true,
                leasesToStop = leasesToStop,
                startupFailure = claimedStartupFailure,
            )
        }
        signalsToComplete.forEach { state ->
            state.cancellationFailure?.let { state.cancelledBeforeRequest.completeExceptionally(it) }
        }
        return cancellation
    }

    private fun finishPendingStartCancellation(cancellation: PendingStartCancellation, timeoutMillis: Long) {
        cancellation.startupFailure?.let { startupFailure ->
            try {
                terminateUnreadyBroker()
            } finally {
                completeBrokerFailure(startupFailure, recordDiagnostic = false)
            }
        }
        cancellation.leasesToStop.forEach { leaseId -> runCatching { stop(leaseId, timeoutMillis) } }
    }

    private fun request(
        operation: String,
        leaseId: String,
        payload: JSONObject?,
        timeoutMillis: Long,
        leaseState: LeaseState? = null,
    ): JSONObject {
        require(
            operation in setOf(
                "start", "stop", "karing-preflight", "restart-singbox", "quiesce-singbox", "inspect-policy-dns",
            ),
        )
        require(timeoutMillis > 0)
        ensureReady(leaseState)
        checkAvailable()
        val requestId = UUID.randomUUID().toString()
        val responseFuture = CompletableFuture<Response>()
        check(pending.putIfAbsent(requestId, responseFuture) == null)
        val requestStartedAtNanos = requestNanoTime()
        val request = JSONObject()
            .put("requestId", requestId)
            .put("operation", operation)
            .put("leaseId", leaseId)
            .put("payload", payload ?: JSONObject.NULL)
        var requestWriter: Thread? = null
        try {
            val writeFuture = CompletableFuture<Unit>()
            requestWriter = Thread(
                {
                    try {
                        synchronized(writeLock) {
                            checkAvailable()
                            val cancellationBeforeWrite = synchronized(stateLock) {
                                leaseState?.cancellationFailure.also { cancellation ->
                                    val startsLease = operation == "start" || operation == "restart-singbox"
                                    if (cancellation == null && leaseState != null && startsLease) {
                                        leaseState.startRequestSent = true
                                    }
                                }
                            }
                            if (cancellationBeforeWrite != null) throw cancellationBeforeWrite
                            val output = requireNotNull(process).outputStream
                            output.write(request.toString().toByteArray(Charsets.UTF_8))
                            output.write('\n'.code)
                            output.flush()
                        }
                        writeFuture.complete(Unit)
                    } catch (writeFailure: Throwable) {
                        writeFuture.completeExceptionally(writeFailure)
                    }
                },
                "ozero-linux-helper-broker-write",
            ).apply {
                isDaemon = true
                start()
            }
            await(
                writeFuture,
                minOf(timeoutMillis, MAX_REQUEST_WRITE_TIMEOUT_MILLIS),
                "Linux helper $operation request write",
            )
        } catch (writeFailure: Throwable) {
            pending.remove(requestId, responseFuture)
            if (writeFailure is LinuxHelperBrokerException && writeFailure.helperDidNotRun) throw writeFailure
            requestWriter?.interrupt()
            val timedOut = writeFailure is LinuxHelperBrokerException &&
                writeFailure.cause is TimeoutException
            val brokerFailure = if (timedOut) {
                writeFailure
            } else {
                LinuxHelperBrokerException("Could not write to the Linux helper session broker", writeFailure)
            }
            if (!closed.get()) {
                failBroker(brokerFailure)
                signalBrokerShutdown()
            }
            // A response can fail validation before flush returns. Closing the failed
            // helper's stdin must not replace the first protocol error with a write error.
            throw (failure.get() as? LinuxHelperBrokerException ?: brokerFailure)
        }
        return try {
            val remainingNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMillis) -
                (requestNanoTime() - requestStartedAtNanos)
            if (remainingNanos <= 0L) {
                throw LinuxHelperBrokerException(
                    "Linux helper $operation timed out",
                    TimeoutException("Linux helper $operation timed out"),
                )
            }
            awaitNanos(responseFuture, remainingNanos, "Linux helper $operation").result
        } catch (requestFailure: Throwable) {
            recordFailure("Linux helper $operation failed", requestFailure)
            throw requestFailure
        } finally {
            pending.remove(requestId, responseFuture)
        }
    }

    private fun ensureReady(leaseState: LeaseState? = null) {
        synchronized(processLock) {
            if (!launchAttempted) {
                synchronized(stateLock) {
                    // A different start may still be preparing its payload. Let that owner
                    // request authorization only once it is ready to send its own request.
                    checkStartupCancellation(leaseState)
                    checkAvailable()
                    launchAttempted = true
                }
                val launched = launchProcess()
                Thread(::readResponses, "ozero-linux-helper-broker-output").apply {
                    isDaemon = true
                    start()
                }
                Thread({ drainDiagnostics(launched.errorStream) }, "ozero-linux-helper-broker-error").apply {
                    isDaemon = true
                    start()
                }
                launched.onExit().thenAccept { exited ->
                    if (!closed.get()) failBroker(brokerExitFailure(exited.exitValue()))
                }
            }
        }
        awaitStartupStage(leaseState, authorizationReady, authorizationTimeoutMillis, "Linux helper authorization") {
            authorizationReceived
        }
        // The readiness future also reports a transport failure between authorized and ready.
        awaitStartupStage(leaseState, ready, startupTimeoutMillis, "Linux helper session broker readiness") {
            readyReceived
        }
        checkAvailable()
    }

    private fun launchProcess(): Process {
        val launched = try {
            launchBroker()
        } catch (launchFailure: Throwable) {
            val brokerFailure = launchFailure as? LinuxHelperBrokerException ?: LinuxHelperBrokerException(
                "Could not launch the Linux privilege session broker",
                launchFailure,
                helperDidNotRun = true,
            )
            try {
                failBroker(brokerFailure)
            } finally {
                launchFinished.complete(Unit)
            }
            throw brokerFailure
        }
        process = launched
        launchFinished.complete(Unit)
        if (closed.get()) {
            terminateUnreadyBroker()
            // No request can be written before ensureReady returns.
            throw LinuxHelperBrokerException(
                "Linux helper session broker is closed",
                helperDidNotRun = true,
            )
        }
        if (failure.get() != null) {
            terminateUnreadyBroker()
            checkAvailable()
        }
        return launched
    }

    private fun awaitStartupStage(
        leaseState: LeaseState?,
        signal: CompletableFuture<Unit>,
        timeoutMillis: Long,
        action: String,
        received: () -> Boolean,
    ) {
        try {
            val completion = if (leaseState == null) {
                signal
            } else {
                CompletableFuture.anyOf(signal, leaseState.cancelledBeforeRequest).thenApply { Unit }
            }
            await(completion, timeoutMillis, action)
        } catch (stageFailure: LinuxHelperBrokerException) {
            checkStartupCancellation(leaseState)
            if (received()) throw stageFailure
            val noLeaseFailure = if (stageFailure.helperDidNotRun) {
                stageFailure
            } else {
                LinuxHelperBrokerException(
                    "${stageFailure.message ?: "$action failed"}; no lease was created",
                    stageFailure,
                    helperDidNotRun = true,
                )
            }
            failBroker(noLeaseFailure)
            terminateUnreadyBroker()
            throw noLeaseFailure
        }
        checkStartupCancellation(leaseState)
    }

    private fun checkStartupCancellation(leaseState: LeaseState?) {
        synchronized(stateLock) { leaseState?.cancellationFailure }?.let { throw it }
    }

    private fun terminateUnreadyBroker() {
        val launched = process ?: return
        if (!unreadyTerminationStarted.compareAndSet(false, true)) return
        runCatching { launched.destroy() }
        signalBrokerShutdown()
        val interrupted = try {
            if (launched.waitFor(STARTUP_TERMINATION_GRACE_MILLIS, TimeUnit.MILLISECONDS)) return
            false
        } catch (_: InterruptedException) {
            true
        }
        try {
            forceUnreadyBrokerExit(launched)
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private fun forceUnreadyBrokerExit(launched: Process) {
        val exited = try {
            launched.destroyForcibly()
            launched.waitFor(STARTUP_TERMINATION_GRACE_MILLIS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } catch (_: RuntimeException) {
            false
        }
        if (!exited) {
            recordFailure(
                "Linux helper authorization process exit could not be confirmed",
                LinuxHelperBrokerException("Linux helper authorization process exit could not be confirmed"),
            )
        }
    }

    private fun signalBrokerShutdown() {
        val launched = process ?: return
        if (!shutdownSignalStarted.compareAndSet(false, true)) return
        Thread(
            {
                if (closeBrokerInput(launched)) awaitSignaledBroker(launched)
            },
            "ozero-linux-helper-broker-failed-shutdown",
        ).apply {
            isDaemon = true
            start()
        }
    }

    private fun closeBrokerInput(launched: Process): Boolean {
        return try {
            // EOF lets the privileged helper clean up without killing its authorization agent.
            // A blocked writer may hold the stream lock, so this runs on the signal thread.
            launched.outputStream.close()
            true
        } catch (failure: Throwable) {
            shutdownSignalStarted.set(false)
            recordFailure("Linux helper could not be signaled", failure)
            false
        }
    }

    private fun awaitSignaledBroker(launched: Process) {
        try {
            if (!launched.waitFor(shutdownTimeoutMillis, TimeUnit.MILLISECONDS)) {
                recordFailure(
                    "Linux helper cleanup did not finish after closing broker input",
                    LinuxHelperBrokerException("Linux helper cleanup is still running"),
                )
            }
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            recordFailure(
                "Linux helper cleanup was interrupted after closing broker input",
                LinuxHelperBrokerException("Linux helper cleanup was interrupted", interrupted),
            )
        } catch (failure: Throwable) {
            recordFailure("Linux helper cleanup could not be observed", failure)
        }
    }

    private fun readResponses() {
        val launched = process ?: return
        try {
            while (true) {
                val line = readBoundedLine(launched.inputStream, MAX_FRAME_BYTES)
                val frame = try {
                    parseHelperFrame(line)
                } catch (invalid: Throwable) {
                    throw LinuxHelperBrokerException("Linux helper returned an invalid protocol frame", invalid)
                }
                if (frame.has("event")) handleEvent(frame) else handleResponse(frame)
            }
        } catch (readFailure: Throwable) {
            val exitCode = if (!readyReceived && readFailure is EOFException) {
                runCatching {
                    if (launched.waitFor(EXIT_STATUS_WAIT_MILLIS, TimeUnit.MILLISECONDS)) launched.exitValue() else null
                }.getOrNull()
            } else {
                null
            }
            val brokerFailure = if (exitCode != null && isAuthorizationExit(exitCode)) {
                brokerExitFailure(exitCode, readFailure)
            } else {
                readFailure
            }
            if (!closed.get()) {
                failBroker(brokerFailure)
                // The failed client is discarded. A helper still reading stdin would otherwise
                // keep its leases alive indefinitely, blocking the next connection.
                if (readyReceived && launched.isAlive) signalBrokerShutdown()
            }
        }
    }

    private fun handleEvent(frame: JSONObject) {
        when (frame.optString("event")) {
            "authorized" -> synchronized(stateLock) {
                validateIdentityEvent(frame, "authorized", "authorization")
                if (authorizationReceived || readyReceived) {
                    throw LinuxHelperBrokerException("Linux helper returned invalid authorization metadata")
                }
                authorizationReceived = true
                authorizationReady.complete(Unit)
            }
            "ready" -> synchronized(stateLock) {
                checkAvailable()
                validateIdentityEvent(frame, "ready", "readiness")
                if (!authorizationReceived || readyReceived) {
                    throw LinuxHelperBrokerException("Linux helper returned invalid readiness metadata")
                }
                readyReceived = true
                ready.complete(Unit)
            }
            "exit" -> {
                if (!ready.isDone) throw LinuxHelperBrokerException("Linux helper sent an exit event before readiness")
                if (!hasExactFields(frame, setOf("event", "leaseId", "exitCode"))) {
                    throw LinuxHelperBrokerException("Linux helper returned invalid lease exit metadata")
                }
                val leaseId = frame.optString("leaseId")
                val rawExitCode = frame.opt("exitCode")
                if (!isLeaseId(leaseId) || rawExitCode !is Int || rawExitCode !in -255..255) {
                    throw LinuxHelperBrokerException("Linux helper returned invalid lease exit metadata")
                }
                leases[leaseId]?.exitSignal?.complete(rawExitCode)
            }
            else -> throw LinuxHelperBrokerException("Linux helper returned an unknown protocol event")
        }
    }

    private fun validateIdentityEvent(frame: JSONObject, eventName: String, metadataName: String) {
        val uid = frame.integer("uid")
        val expectedEvent = hasExactFields(frame, setOf("event", "version", "uid")) &&
            frame.opt("event") == eventName
        if (!expectedEvent || frame.opt("version") != PROTOCOL_VERSION || uid == null) {
            throw LinuxHelperBrokerException("Linux helper returned invalid $metadataName metadata")
        }
        val expected = try {
            expectedUid()
        } catch (uidFailure: Throwable) {
            throw LinuxHelperBrokerException("Could not verify the Linux helper caller identity", uidFailure)
        }
        if (uid != expected) {
            throw LinuxHelperBrokerException("Linux helper caller identity did not match the desktop user")
        }
    }

    private fun handleResponse(frame: JSONObject) {
        if (!ready.isDone || ready.isCompletedExceptionally) {
            throw LinuxHelperBrokerException("Linux helper returned a response before readiness")
        }
        val requestId = frame.optString("requestId")
        if (!isLeaseId(requestId)) throw LinuxHelperBrokerException("Linux helper returned an invalid request identity")
        val responseFuture = pending[requestId] ?: return
        val ok = frame.opt("ok")
        if (ok !is Boolean) {
            throw LinuxHelperBrokerException("Linux helper response has no status")
        }
        if (!ok) {
            val keys = frame.keys().asSequence().toSet()
            val legacy = keys == setOf("requestId", "ok", "error")
            val structured = keys == setOf("requestId", "ok", "error", "error_code", "error_params")
            if (!legacy && !structured) {
                throw LinuxHelperBrokerException("Linux helper returned an invalid error response")
            }
            val rawError = frame.opt("error") as? String
                ?: throw LinuxHelperBrokerException("Linux helper returned an invalid error response")
            val error = rawError.take(MAX_ERROR_CHARS).replace('\n', ' ').replace('\r', ' ')
            val code = if (structured) {
                frame.opt("error_code") as? String
                    ?: throw LinuxHelperBrokerException("Linux helper returned an invalid error response")
            } else {
                "HELPER_FAILED"
            }
            val params = if (structured) {
                frame.optJSONObject("error_params")
                    ?: throw LinuxHelperBrokerException("Linux helper returned invalid error parameters")
            } else {
                JSONObject()
            }
            if (code !in HELPER_ERROR_CODES || !hasSafeErrorParams(code, params)) {
                throw LinuxHelperBrokerException("Linux helper returned an unsupported error code")
            }
            val dependency = LinuxHelperDependency.fromCode(code, params) ?: LinuxHelperDependency.fromResponse(error)
            responseFuture.completeExceptionally(
                LinuxHelperBrokerException(
                    dependency?.installHint ?: linuxHelperFailureText(code, params),
                    missingDependency = dependency,
                    errorCode = code,
                    conflictInterface = params.opt("interface") as? String,
                    conflictOwner = params.opt("owner") as? String,
                    handoverManager = params.opt("handoverManager") as? String,
                    residualRule = if (code == "ROUTING_POLICY_UNVERIFIED") residualRoutingRule(params) else null,
                ),
            )
            return
        }
        if (!hasExactFields(frame, setOf("requestId", "ok", "result"))) {
            throw LinuxHelperBrokerException("Linux helper returned an invalid operation result")
        }
        val result = frame.optJSONObject("result")
            ?: throw LinuxHelperBrokerException("Linux helper returned an invalid operation result")
        responseFuture.complete(Response(requestId, result))
    }

    private fun parseReady(result: JSONObject): LinuxHelperReady {
        if (result.keys().asSequence().any { it !in READY_METADATA_FIELDS }) {
            throw LinuxHelperBrokerException("Linux helper returned unexpected readiness metadata")
        }
        val readyValue = if (result.has("ready")) {
            result.opt("ready") as? String
                ?: throw LinuxHelperBrokerException("Linux helper returned invalid readiness metadata")
        } else {
            null
        }
        val pid = if (result.has("pid")) {
            result.integer("pid")?.takeIf { it > 0 }
                ?: throw LinuxHelperBrokerException("Linux helper returned an invalid process identity")
        } else {
            null
        }
        val port = if (result.has("port")) {
            result.integer("port")?.takeIf { it in 1L..MAX_PORT }?.toInt()
                ?: throw LinuxHelperBrokerException("Linux helper returned an invalid port")
        } else {
            null
        }
        val encodedToken = if (result.has("token")) {
            result.opt("token") as? String
                ?: throw LinuxHelperBrokerException("Linux helper returned invalid session credentials")
        } else {
            null
        }
        val token = encodedToken?.let {
            LinuxHelperRelayToken.decodeAndClear(it.toByteArray(Charsets.US_ASCII))
                ?: throw LinuxHelperBrokerException("Linux helper returned invalid session credentials")
        }
        return LinuxHelperReady(readyValue, pid, port, token)
    }

    private fun failBroker(failureCause: Throwable, recordDiagnostic: Boolean = true) {
        // Authorization alone cannot create a lease. Classify EOF and process exit identically
        // before publishing the failure, even if a buffered ready frame arrives afterwards.
        val terminal = synchronized(stateLock) {
            val cause = if (!readyReceived && (failureCause as? LinuxHelperBrokerException)?.helperDidNotRun != true) {
                LinuxHelperBrokerException(
                    "${failureCause.message ?: "Linux helper failed before readiness"}; no lease was created",
                    failureCause,
                    helperDidNotRun = true,
                )
            } else {
                failureCause
            }
            if (!failure.compareAndSet(null, cause)) return
            cause
        }
        runCatching {
            onBrokerFailure?.invoke(readyReceived && !cleanupCompleted)
        }
        completeBrokerFailure(terminal, recordDiagnostic)
    }

    private fun completeBrokerFailure(failureCause: Throwable, recordDiagnostic: Boolean) {
        if (recordDiagnostic) recordFailure("Linux helper session broker failed", failureCause)
        authorizationReady.completeExceptionally(failureCause)
        ready.completeExceptionally(failureCause)
        pending.forEach { (_, future) -> future.completeExceptionally(failureCause) }
        pending.clear()
        leases.values.forEach { lease -> lease.exitSignal.completeExceptionally(failureCause) }
        // Keep potentially owned leases until recovery finishes. Concurrent stop callers must
        // share the same recovery future even after the broker has failed.
        if (!readyReceived) leases.clear()
    }

    private fun recordFailure(message: String, failureCause: Throwable) {
        if (!loggedFailures.add(failureCause)) return
        runCatching { diagnosticLogger(message, failureCause) }
    }

    internal fun recordShutdownFailure(failureCause: Throwable) {
        recordFailure("Linux helper lease cleanup failed during shutdown", failureCause)
    }

    private fun hasExactFields(frame: JSONObject, expected: Set<String>): Boolean =
        frame.keys().asSequence().toSet() == expected

    private fun checkAvailable() {
        failure.get()?.let { throw it }
        if (closed.get()) throw LinuxHelperBrokerException("Linux helper session broker is closed")
    }

    @Synchronized
    override fun close() {
        if (closeCompleted) return
        val launching = synchronized(stateLock) {
            closed.set(true)
            launchAttempted
        }
        if (launching) awaitLaunchForShutdown()
        process?.let { launched ->
            if (readyReceived) {
                signalBrokerShutdown()
            } else {
                failBroker(LinuxHelperBrokerException("Linux helper session broker closed"), recordDiagnostic = false)
                terminateUnreadyBroker()
            }
            awaitProcessShutdown(launched)
        }
        failBroker(LinuxHelperBrokerException("Linux helper session broker closed"), recordDiagnostic = false)
        closeCompleted = true
    }

    private fun awaitLaunchForShutdown() {
        try {
            launchFinished.get(shutdownTimeoutMillis, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            throw LinuxHelperBrokerException("Linux helper launch is still in progress during shutdown")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw LinuxHelperBrokerException("Linux helper shutdown was interrupted during launch")
        }
    }

    private fun awaitProcessShutdown(launched: Process) {
        val exited = try {
            launched.waitFor(shutdownTimeoutMillis, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            failBroker(LinuxHelperBrokerException("Linux helper cleanup was interrupted during shutdown"))
            Thread.currentThread().interrupt()
            throw LinuxHelperBrokerException(
                "Linux helper cleanup was interrupted; helper remains alive to finish cleanup",
            )
        }
        if (!exited) {
            val cleanupFailure = LinuxHelperBrokerException("Linux helper did not finish lease cleanup before shutdown")
            failBroker(cleanupFailure)
            throw cleanupFailure
        }
        checkProcessShutdown(launched)
    }

    private fun checkProcessShutdown(launched: Process) {
        val helperNeverRan = (failure.get() as? LinuxHelperBrokerException)?.helperDidNotRun == true &&
            !readyReceived
        if (launched.exitValue() != 0 && !helperNeverRan) {
            val cleanupFailure = LinuxHelperBrokerException(
                "Linux helper reported failed lease cleanup during shutdown",
            )
            failBroker(cleanupFailure)
            throw cleanupFailure
        }
        cleanupCompleted = launched.exitValue() == 0 && !helperNeverRan
    }

    private fun brokerExitFailure(exitCode: Int, cause: Throwable? = null): LinuxHelperBrokerException {
        val code = when {
            authorizationReceived -> null
            exitCode == 80 -> AUTH_AGENT_DISPLAY_UNAVAILABLE
            exitCode == 81 -> AUTH_AGENT_REGISTRATION_FAILED
            exitCode == 82 -> AUTH_AGENT_SECURITY_FAILED
            exitCode == 83 -> AUTH_AGENT_LAUNCH_FAILED
            exitCode == 84 -> AUTH_AGENT_REQUEST_REJECTED
            exitCode == 85 -> AUTH_AGENT_NO_PROMPT
            exitCode == 86 -> AUTH_AGENT_AUTHENTICATION_FAILED
            exitCode == PKEXEC_AUTHORIZATION_DENIED -> POLKIT_CANCELLED
            exitCode == PKEXEC_ERROR -> POLKIT_FAILED
            else -> null
        }
        return LinuxHelperBrokerException(
            code?.let { linuxHelperFailureText(it, JSONObject()) }
                ?: "Linux helper session broker exited with status $exitCode",
            cause,
            helperDidNotRun = !readyReceived && isAuthorizationExit(exitCode),
            errorCode = code,
        )
    }

    private fun drainDiagnostics(input: InputStream) {
        drainLinuxHelperDiagnostics(input, ::recordFailure, engineLogLogger)
    }

    private fun <T> await(future: CompletableFuture<T>, timeoutMillis: Long, action: String): T =
        awaitNanos(future, TimeUnit.MILLISECONDS.toNanos(timeoutMillis), action)

    private fun <T> awaitNanos(future: CompletableFuture<T>, timeoutNanos: Long, action: String): T {
        return try {
            future.get(timeoutNanos, TimeUnit.NANOSECONDS)
        } catch (timeout: TimeoutException) {
            throw LinuxHelperBrokerException("$action timed out", timeout)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw LinuxHelperBrokerException("$action was interrupted", interrupted)
        } catch (failed: ExecutionException) {
            throw executionFailure(action, failed)
        }
    }

    private fun executionFailure(action: String, failure: ExecutionException): LinuxHelperBrokerException {
        val cause = failure.cause ?: failure
        return cause as? LinuxHelperBrokerException ?: LinuxHelperBrokerException("$action failed", cause)
    }

    private companion object {
        const val PROTOCOL_VERSION = 1
        const val MAX_FRAME_BYTES = 1_048_576
        const val MAX_ERROR_CHARS = 512
        const val MAX_PORT = 65_535
        val AUTH_AGENT_EXIT_CODES = 80..86
        const val PKEXEC_AUTHORIZATION_DENIED = 126
        const val PKEXEC_ERROR = 127
        const val EXIT_STATUS_WAIT_MILLIS = 250L
        const val STARTUP_TERMINATION_GRACE_MILLIS = 250L
        const val MAX_REQUEST_WRITE_TIMEOUT_MILLIS = 5_000L
        const val CLEANUP_TIMEOUT_MILLIS = 120_000L
        const val MAX_DIAGNOSTIC_FRAME_BYTES = 8_192
        val READY_METADATA_FIELDS = setOf("ready", "pid", "port", "token")

        fun isAuthorizationExit(exitCode: Int): Boolean =
            exitCode in AUTH_AGENT_EXIT_CODES ||
                exitCode == PKEXEC_AUTHORIZATION_DENIED ||
                exitCode == PKEXEC_ERROR

        fun readBoundedLine(input: InputStream, maxBytes: Int): String {
            val bytes = ByteArrayOutputStream()
            while (true) {
                val value = input.read()
                if (value < 0) throw EOFException("Linux helper session broker closed its output")
                if (value == '\n'.code) {
                    val line = bytes.toByteArray()
                    val length = if (line.lastOrNull() == '\r'.code.toByte()) line.size - 1 else line.size
                    return try {
                        line.decodeToString(endIndex = length, throwOnInvalidSequence = true)
                    } catch (invalid: java.nio.charset.CharacterCodingException) {
                        throw LinuxHelperBrokerException("Linux helper returned an invalid protocol frame", invalid)
                    }
                }
                if (bytes.size() >= maxBytes) {
                    throw LinuxHelperBrokerException("Linux helper frame exceeded its size limit")
                }
                bytes.write(value)
            }
        }
    }
}

internal class LinuxHelperLeaseRecoveryRegistry {
    private val lock = Any()
    private val knownLeaseIds = linkedSetOf<String>()
    private val orphanedLeaseIds = linkedSetOf<String>()
    private val yieldingLeaseIds = linkedSetOf<String>()

    fun track(leaseId: String) = synchronized(lock) {
        knownLeaseIds += leaseId
    }

    fun brokerFailed(helperMayHaveOwnedLeases: Boolean) = synchronized(lock) {
        if (helperMayHaveOwnedLeases) orphanedLeaseIds.addAll(knownLeaseIds)
    }

    fun stopped(leaseId: String) = synchronized(lock) {
        knownLeaseIds.remove(leaseId)
        orphanedLeaseIds.remove(leaseId)
        yieldingLeaseIds.remove(leaseId)
    }

    fun yielded(leaseId: String) = synchronized(lock) {
        if (leaseId in knownLeaseIds) yieldingLeaseIds.add(leaseId) else false
    }

    fun isYielding(leaseId: String): Boolean = synchronized(lock) { leaseId in yieldingLeaseIds }

    fun stop(
        leaseId: String,
        timeoutMillis: Long,
        active: LinuxHelperSessionBrokerClient?,
        replacement: () -> LinuxHelperSessionBrokerClient,
    ) {
        require(timeoutMillis > 0)
        // A replacement's local lease map cannot confirm cleanup for the previous broker.
        val orphaned = synchronized(lock) { leaseId in orphanedLeaseIds }
        if (active == null || orphaned) {
            if (!contains(leaseId)) return
            validateLinuxHelperLeaseId(leaseId)
            replacement().stopOrphanedLease(leaseId, timeoutMillis, isYielding(leaseId))
        } else {
            active.stop(leaseId, timeoutMillis)
        }
        stopped(leaseId)
    }

    fun orphanedInCleanupOrder(): List<String> = synchronized(lock) {
        orphanedLeaseIds.toList().asReversed()
    }

    fun recoverOrphaned(recoverLease: (String) -> Unit) {
        orphanedInCleanupOrder().forEach { leaseId ->
            recoverLease(leaseId)
            stopped(leaseId)
        }
    }

    fun contains(leaseId: String): Boolean = synchronized(lock) {
        leaseId in knownLeaseIds
    }
}

/** A broker session resolves its private log path once, even when both callbacks write concurrently. */
internal class LinuxHelperBrokerLog(createStore: () -> DesktopLogStore = { DesktopLogStore() }) {
    private val store by lazy(createStore)

    fun failure(message: String, cause: Throwable) =
        DesktopConnectionDiagnostics.recordFailure(store, "Linux helper broker", message, cause)

    fun engine(level: DesktopLogStore.Level, component: String, message: String) =
        store.append(level, component, message)
}

/** Prefer the JVM's XWayland display for this child only. Never override an explicit GTK backend. */
internal fun configureAuthAgentDisplay(
    environment: MutableMap<String, String>,
    usesX11: () -> Boolean = {
        java.awt.Window.getWindows().any { it.isShowing && it.toolkit.javaClass.name == "sun.awt.X11.XToolkit" }
    },
) {
    if ("GDK_BACKEND" in environment || environment["WAYLAND_DISPLAY"].isNullOrBlank()) return
    if (!environment["DISPLAY"].isNullOrBlank() && usesX11()) {
        environment["GDK_BACKEND"] = "x11,wayland"
    }
}

internal object LinuxHelperSessionBroker {
    private const val PKEXEC = "/usr/bin/pkexec"
    private const val HELPER = "/usr/libexec/ozero/ozero-net-helper"
    private const val AUTH_AGENT = "/usr/libexec/ozero/ozero-auth-agent"

    private val lock = Any()
    private val packageSmokePermit = Semaphore(1, true)
    private val recoveryLock = Any()
    private val recoveryRegistry = LinuxHelperLeaseRecoveryRegistry()
    private val shutdownHookInstalled = AtomicBoolean(false)
    private val dnsInspectionExecutor = ThreadPoolExecutor(
        1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(1),
        { task -> Thread(task, "ozero-linux-dns-inspection").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy(),
    )

    @Volatile
    private var client: LinuxHelperSessionBrokerClient? = null

    fun isAvailable(): Boolean = runCatching {
        requireTrustedExecutable(Path.of(PKEXEC))
        requireTrustedExecutable(Path.of(HELPER))
        requireTrustedExecutable(Path.of(AUTH_AGENT))
        true
    }.getOrDefault(false)

    fun karingPreflight(): JSONObject = getClient().karingPreflight()

    fun inspectPolicyDns(leaseId: String, timeoutMillis: Long): JSONObject {
        // Inspection is only meaningful for the already authorized broker and its live lease.
        val active = checkNotNull(client) { "The owned Linux helper is unavailable" }
        // A cancelled UI probe must not interrupt a partially written broker frame.
        // A bounded daemon finishes any in-flight read-only request independently.
        val future = dnsInspectionExecutor.submit<JSONObject> { active.inspectPolicyDns(leaseId, timeoutMillis) }
        try {
            return future.get(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw interrupted
        } catch (failed: ExecutionException) {
            throw failed.cause ?: failed
        } finally {
            future.cancel(false)
        }
    }

    fun start(
        leaseId: String,
        payload: JSONObject,
        timeoutMillis: Long = 120_000,
        onCleanupFailed: (String) -> Unit = {},
    ): LinuxHelperSessionLease = startCancellable(leaseId, payload, timeoutMillis, null, onCleanupFailed)

    fun startCancellable(
        leaseId: String,
        payload: JSONObject,
        timeoutMillis: Long,
        cancelRequested: AtomicBoolean?,
        onCleanupFailed: (String) -> Unit,
    ): LinuxHelperSessionLease {
        validateLinuxHelperLeaseId(leaseId)
        require(timeoutMillis > 0)
        synchronized(recoveryLock) {
            checkStartCancellation(cancelRequested)
            recoveryRegistry.recoverOrphaned { orphanId -> stopOrphanedLease(orphanId, timeoutMillis) }
            recoveryRegistry.track(leaseId)
        }
        val active = getClient()
        return try {
            active.startCancellable(leaseId, payload, timeoutMillis, cancelRequested, onCleanupFailed)
        } catch (failure: Throwable) {
            if (failure is LinuxHelperBrokerException && failure.helperDidNotRun) {
                recoveryRegistry.stopped(leaseId)
                if (failure.discardBroker) discardClient(active)
            }
            throw failure
        }
    }

    val restartClassifier: (String, Long) -> LinuxHelperSessionLease = { leaseId, timeoutMillis ->
        // Recovery belongs to the existing privileged broker, never a fresh helper.
        val active = checkNotNull(client) { "The owned Linux helper is unavailable" }
        active.restartClassifier(leaseId, timeoutMillis)
    }

    val quiesceClassifier: (String, Long) -> Unit = { leaseId, timeoutMillis ->
        val active = checkNotNull(client) { "The owned Linux helper is unavailable" }
        active.quiesceClassifier(leaseId, timeoutMillis)
    }

    fun markYieldForActiveLeases() {
        client?.markYieldForActiveLeases()
    }

    fun stop(leaseId: String, timeoutMillis: Long = 120_000) {
        recoveryRegistry.stop(leaseId, timeoutMillis, client, ::getClient)
    }

    fun cancelPendingStarts(modes: Set<String>, timeoutMillis: Long = 120_000): Boolean =
        client?.cancelPendingStarts(modes, timeoutMillis) ?: false

    fun cancelPendingStartsAsync(modes: Set<String>, timeoutMillis: Long = 120_000): Boolean =
        client?.cancelPendingStartsAsync(modes, timeoutMillis) ?: false

    internal fun installClientForPackageSmoke(smokeClient: LinuxHelperSessionBrokerClient): AutoCloseable {
        packageSmokePermit.acquireUninterruptibly()
        try {
            synchronized(lock) {
                check(client == null) { "A Linux helper session is already active during package smoke" }
                client = smokeClient
            }
        } catch (failure: Throwable) {
            packageSmokePermit.release()
            throw failure
        }
        val closed = AtomicBoolean(false)
        return AutoCloseable {
            if (closed.compareAndSet(false, true)) {
                try {
                    synchronized(lock) {
                        check(client == null || client === smokeClient) {
                            "The Linux helper session changed while package smoke was running"
                        }
                        client = null
                    }
                } finally {
                    packageSmokePermit.release()
                }
            }
        }
    }

    private fun getClient(): LinuxHelperSessionBrokerClient = synchronized(lock) {
        client ?: createClient().also { broker ->
            client = broker
            if (shutdownHookInstalled.compareAndSet(false, true)) {
                Runtime.getRuntime().addShutdownHook(
                    Thread({
                        client?.let { activeClient ->
                            runCatching { activeClient.close() }
                                .onFailure(activeClient::recordShutdownFailure)
                        }
                    }, "ozero-linux-helper-broker-shutdown"),
                )
            }
        }
    }

    internal fun createClient(
        pkexecPath: Path = Path.of(PKEXEC),
        helperPath: Path = Path.of(HELPER),
        authorizationTimeoutMillis: Long = 120_000,
        startupTimeoutMillis: Long = 15_000,
        defaultRequestTimeoutMillis: Long = 120_000,
        shutdownTimeoutMillis: Long = 60_000,
        processLauncher: (List<String>) -> Process = { command ->
            val builder = ProcessBuilder(command)
            if (command.singleOrNull() == AUTH_AGENT) {
                configureAuthAgentDisplay(builder.environment())
                startSelfParentBoundLinuxProcess(builder)
            } else {
                builder.start()
            }
        },
        diagnosticLogger: ((String, Throwable) -> Unit)? = null,
        engineLogLogger: ((DesktopLogStore.Level, String, String) -> Unit)? = null,
    ): LinuxHelperSessionBrokerClient {
        val defaultLogs = LinuxHelperBrokerLog()
        lateinit var created: LinuxHelperSessionBrokerClient
        created = LinuxHelperSessionBrokerClient(
            launchBroker = {
                requireTrustedExecutable(pkexecPath)
                requireTrustedExecutable(helperPath)
                val agent = Path.of(AUTH_AGENT)
                val installedAgent = pkexecPath == Path.of(PKEXEC) && helperPath == Path.of(HELPER)
                if (installedAgent) {
                    try {
                        requireTrustedExecutable(agent)
                    } catch (failure: Exception) {
                        throw LinuxHelperBrokerException(
                            linuxHelperFailureText(AUTH_AGENT_SECURITY_FAILED, JSONObject()),
                            failure,
                            helperDidNotRun = true,
                            errorCode = AUTH_AGENT_SECURITY_FAILED,
                        )
                    }
                }
                processLauncher(
                    if (installedAgent) {
                        listOf(agent.toString())
                    } else {
                        listOf(pkexecPath.toString(), helperPath.toString(), "session")
                    },
                )
            },
            authorizationTimeoutMillis = authorizationTimeoutMillis,
            startupTimeoutMillis = startupTimeoutMillis,
            defaultRequestTimeoutMillis = defaultRequestTimeoutMillis,
            shutdownTimeoutMillis = shutdownTimeoutMillis,
            diagnosticLogger = diagnosticLogger ?: defaultLogs::failure,
            engineLogLogger = engineLogLogger ?: defaultLogs::engine,
            recoverOrphanedLease = { leaseId, timeoutMillis ->
                discardClient(created)
                stopOrphanedLease(leaseId, timeoutMillis)
            },
            onLeaseStopped = { leaseId -> recoveryRegistry.stopped(leaseId) },
            onLeaseYielded = { leaseId -> recoveryRegistry.yielded(leaseId) },
            onBrokerFailure = { helperMayHaveOwnedLeases ->
                synchronized(lock) {
                    recoveryRegistry.brokerFailed(helperMayHaveOwnedLeases)
                    discardClient(created)
                }
            },
        )
        return created
    }

    private fun stopOrphanedLease(leaseId: String, timeoutMillis: Long) {
        validateLinuxHelperLeaseId(leaseId)
        val replacement = getClient()
        replacement.stopOrphanedLease(leaseId, timeoutMillis, recoveryRegistry.isYielding(leaseId))
        recoveryRegistry.stopped(leaseId)
    }

    private fun discardClient(expected: LinuxHelperSessionBrokerClient) {
        synchronized(lock) {
            if (client === expected) client = null
        }
    }

    internal fun requireTrustedExecutable(path: Path) {
        require(!Files.isSymbolicLink(path) && Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            "Installed Linux helper executable is unavailable or unsafe"
        }
        val uid = Files.getAttribute(path, "unix:uid", java.nio.file.LinkOption.NOFOLLOW_LINKS) as? Number
            ?: throw IOException("Could not verify Linux helper executable ownership")
        val permissions = Files.getPosixFilePermissions(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)
        require(
            uid.toInt() == 0 &&
                java.nio.file.attribute.PosixFilePermission.GROUP_WRITE !in permissions &&
                java.nio.file.attribute.PosixFilePermission.OTHERS_WRITE !in permissions &&
                Files.isExecutable(path)
        ) { "Installed Linux helper executable is unavailable or unsafe" }
    }
}

private val LINUX_HELPER_INTERFACE = Regex("(?i:ozero)[A-Za-z0-9_.-]{0,10}")

internal fun validateLinuxHelperInterfaceName(name: String) {
    require(LINUX_HELPER_INTERFACE.matches(name)) { "Invalid Linux interface name" }
}

private fun isLeaseId(value: String): Boolean =
    runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)

internal fun validateLinuxHelperLeaseId(leaseId: String) {
    require(isLeaseId(leaseId)) {
        "Invalid Linux helper lease identifier"
    }
}
