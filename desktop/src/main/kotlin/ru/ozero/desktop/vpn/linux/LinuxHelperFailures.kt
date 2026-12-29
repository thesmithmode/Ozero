package ru.ozero.desktop.vpn.linux

import org.json.JSONObject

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
internal const val POLKIT_CANCELLED = "POLKIT_CANCELLED"
internal const val POLKIT_FAILED = "POLKIT_FAILED"
internal const val AUTH_AGENT_DISPLAY_UNAVAILABLE = "AUTH_AGENT_DISPLAY_UNAVAILABLE"
internal const val AUTH_AGENT_REGISTRATION_FAILED = "AUTH_AGENT_REGISTRATION_FAILED"
internal const val AUTH_AGENT_SECURITY_FAILED = "AUTH_AGENT_SECURITY_FAILED"
internal const val AUTH_AGENT_LAUNCH_FAILED = "AUTH_AGENT_LAUNCH_FAILED"
internal const val AUTH_AGENT_REQUEST_REJECTED = "AUTH_AGENT_REQUEST_REJECTED"
internal const val AUTH_AGENT_NO_PROMPT = "AUTH_AGENT_NO_PROMPT"
internal const val AUTH_AGENT_AUTHENTICATION_FAILED = "AUTH_AGENT_AUTHENTICATION_FAILED"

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
    "ROUTE_CONFLICT" -> routeConflictFailureText(params)
    "ROUTING_POLICY_UNVERIFIED" -> residualRoutingFailureText(params)
    "ROUTES_UNAVAILABLE" -> "Не удалось проверить таблицу маршрутов. Проверьте iproute2 и системный журнал."
    "ROUTE_TABLE_IN_USE" -> "Таблица маршрутов Ozero уже занята. Проверьте активные VPN-подключения."
    else -> linuxHelperGeneralFailureText(code, params)
}

private fun linuxHelperGeneralFailureText(code: String, params: JSONObject): String = when (code) {
    "START_CANCELLED" -> "Подключение отменено."
    "RESOLVER_UNAVAILABLE" ->
        "Не удалось проверить состояние DNS для VPN. Проверьте состояние systemd-resolved " +
            "командой systemctl status systemd-resolved и журнал Ozero, затем повторите подключение. " +
            "Ozero не переключал системный резолвер."
    "RESOLVER_ACCESS_DENIED" ->
        "systemd-resolved отказал в доступе к DNS через D-Bus. Проверьте права службы и журнал."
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
    "DNS_SETUP_FAILED" ->
        "Не удалось настроить или проверить DNS через VPN. Проверьте настройки DNS и системный журнал."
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

internal val HELPER_ERROR_CODES = setOf(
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

internal fun residualRoutingRule(params: JSONObject): LinuxResidualRoutingRule? {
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

internal fun hasSafeErrorParams(code: String, params: JSONObject): Boolean = when (code) {
    "ROUTING_POLICY_UNVERIFIED" -> params.length() == 0 || residualRoutingRule(params) != null
    "ROUTE_CONFLICT" -> hasSafeRouteConflictParams(params)
    "PORT_IN_USE" -> params.keys().asSequence().toSet() == setOf("engine") &&
        params.optString("engine") == "byedpi"
    "DEPENDENCY_MISSING" -> LinuxHelperDependency.fromCode(code, params) != null
    "TOOL_UNSUPPORTED" -> params.keys().asSequence().toSet() == setOf("tool") &&
        params.optString("tool") == "iproute2"
    "ENGINE_START_FAILED" -> params.keys().asSequence().toSet() == setOf("engine") &&
        params.optString("engine") in HELPER_ENGINE_NAMES
    else -> params.length() == 0
}

private fun hasSafeRouteConflictParams(params: JSONObject): Boolean = params.length() == 0 ||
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
