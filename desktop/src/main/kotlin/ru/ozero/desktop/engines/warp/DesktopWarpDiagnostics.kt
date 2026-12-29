package ru.ozero.desktop.engines.warp

import ru.ozero.desktop.settings.DesktopConnectionDiagnostics
import ru.ozero.desktop.vpn.linux.linuxHelperFailureDetails
import ru.ozero.desktop.vpn.linux.linuxHelperInstallHint

internal enum class WarpHostPlatform { LINUX, WINDOWS, UNSUPPORTED }

internal fun currentWarpPlatform(): WarpHostPlatform {
    val osName = System.getProperty("os.name").orEmpty()
    val architecture = System.getProperty("os.arch").lowercase()
    if (architecture !in setOf("amd64", "x86_64", "x64")) return WarpHostPlatform.UNSUPPORTED
    return when {
        osName.startsWith("Linux", ignoreCase = true) -> WarpHostPlatform.LINUX
        osName.startsWith("Windows", ignoreCase = true) -> WarpHostPlatform.WINDOWS
        else -> WarpHostPlatform.UNSUPPORTED
    }
}

private fun safeWarpError(): String = when (currentWarpPlatform()) {
    WarpHostPlatform.LINUX ->
        "Подключение WARP не удалось. Проверьте nftables или работу службы systemd-resolved, " +
            "установку helper/runtime и права pkexec."
    WarpHostPlatform.WINDOWS ->
        "Подключение WARP не удалось. Проверьте установленную системную VPN-службу Windows и профиль."
    WarpHostPlatform.UNSUPPORTED -> "WARP доступен только на Linux x64 и Windows x64."
}

internal fun safeWarpError(failure: Throwable): String {
    linuxHelperInstallHint(failure)?.let { return it }
    val errorCode = linuxHelperFailureDetails(failure)?.errorCode
    if (errorCode != null) return DesktopConnectionDiagnostics.sanitizeFailure(failure, safeWarpError())
    return when {
        failure.causesContain("A conflicting VPN route policy is active") ||
            failure.causesContain("An earlier routing policy rule can bypass the Ozero tunnel") ->
            "Обнаружено правило маршрутизации другого VPN. " +
                "Отключите другой VPN и повторите подключение; Ozero не менял чужие маршруты."
        currentWarpPlatform() == WarpHostPlatform.LINUX &&
            failure.causesContain("peer did not complete a handshake") ->
            "WARP peer не ответил на handshake за отведённое время. Проверьте профиль и сетевую доступность endpoint."
        else -> safeWarpError()
    }
}

private fun Throwable.causesContain(message: String): Boolean {
    val visited = mutableSetOf<Throwable>()
    var current: Throwable? = this
    while (current != null && visited.add(current)) {
        if (current.message?.contains(message, ignoreCase = true) == true) return true
        current = current.cause
    }
    return false
}

internal fun safeWarpStopError(): String = when (currentWarpPlatform()) {
    WarpHostPlatform.LINUX -> "Не удалось полностью очистить WARP tunnel/route lease. Нажмите «Отключить» повторно."
    WarpHostPlatform.WINDOWS ->
        "Не удалось полностью очистить WARP runtime и сетевые правила Windows. Повторите отключение."
    WarpHostPlatform.UNSUPPORTED -> "Не удалось завершить очистку WARP runtime. Повторите отключение."
}
