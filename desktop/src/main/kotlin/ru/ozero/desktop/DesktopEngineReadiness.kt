package ru.ozero.desktop

import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.settings.DesktopEngineOption

// Desktop TGWSS is not released until its installed and live-provider gates pass.
// This capability is independent of instantiated engine runtime support.
internal const val DESKTOP_TGWSS_RELEASE_READY = false

internal data class DesktopEngineReadiness(
    val warpSupported: Boolean = false,
    val byeDpiSupported: Boolean = false,
    val byeDpiUnavailableReason: String? = null,
    val singboxConfigured: Boolean = false,
    val operaConfigured: Boolean = false,
    val masqueConfigured: Boolean = false,
    val fptnConfigured: Boolean = false,
    val urNetworkSupported: Boolean = false,
    val gfVpnSupported: Boolean = false,
    val gfVpnConfigured: Boolean = false,
) {
    fun isAvailable(engineId: String): Boolean = when (engineId) {
        DesktopEngineOption.WARP.name -> warpSupported
        DesktopEngineOption.BYEDPI.name -> byeDpiSupported
        DesktopEngineOption.SINGBOX.name -> singboxConfigured
        DesktopEngineOption.OPERA.name -> operaConfigured
        DesktopEngineOption.MASQUE.name -> masqueConfigured
        DesktopEngineOption.FPTN.name -> fptnConfigured
        DesktopEngineOption.URNETWORK.name -> urNetworkSupported
        DesktopEngineOption.GFVPN.name -> gfVpnSupported && gfVpnConfigured
        else -> false
    }

    fun isSupported(engineId: String): Boolean = when (engineId) {
        DesktopEngineOption.WARP.name -> warpSupported
        DesktopEngineOption.BYEDPI.name -> byeDpiSupported
        DesktopEngineOption.URNETWORK.name -> urNetworkSupported
        DesktopEngineOption.GFVPN.name -> gfVpnSupported
        DesktopEngineOption.TGWSS.name -> DESKTOP_TGWSS_RELEASE_READY
        else -> DesktopEngineOption.entries.any { it.name == engineId }
    }

    fun unavailableReason(engineIds: List<String>, warpUnavailableReason: String): String? {
        if (engineIds.any(::isAvailable)) return null
        return engineIds.firstNotNullOfOrNull { engineId ->
            if (engineId == DesktopEngineOption.WARP.name && !warpSupported) {
                warpUnavailableReason.takeIf { it.isNotBlank() }
            } else if (engineId == DesktopEngineOption.BYEDPI.name && !byeDpiSupported) {
                byeDpiUnavailableReason?.takeIf { it.isNotBlank() }
            } else {
                setupMessage(engineId)
            }
        } ?: NO_AVAILABLE_ENGINE
    }

    fun setupMessage(engineId: String): String? {
        if (!isSupported(engineId) || isAvailable(engineId)) return null
        return when (engineId) {
            DesktopEngineOption.SINGBOX.name -> "Импортируйте или выберите профиль Sing-box в его настройках."
            DesktopEngineOption.OPERA.name -> "Добавьте адрес сервера Opera Proxy в настройках движка."
            DesktopEngineOption.MASQUE.name -> "Добавьте профиль WARP 2 (MASQUE) в настройках движка."
            DesktopEngineOption.FPTN.name -> "Импортируйте токен FPTN и выберите сервер в настройках движка."
            DesktopEngineOption.GFVPN.name -> "Добавьте ссылку на сервер или подписку в настройках gfVPN."
            else -> null
        }
    }
}

private const val NO_AVAILABLE_ENGINE =
    "Нет доступного протокола: включите или настройте хотя бы один движок в настройках."

internal suspend fun finalizeDesktopEngineStart(
    startedOutcome: DesktopEngineStartOutcome,
    advanceActiveSession: () -> Boolean,
    disconnectSessions: suspend () -> Boolean,
    onSessionActive: suspend () -> Unit,
): DesktopEngineStartOutcome {
    if (startedOutcome != DesktopEngineStartOutcome.Started) return startedOutcome
    if (advanceActiveSession()) {
        onSessionActive()
        return startedOutcome
    }
    return DesktopEngineStartOutcome.Failed(
        cleanupComplete = disconnectSessions(),
        message = "Подключение было остановлено до завершения запуска. Проверьте журнал и повторите подключение.",
        errorCode = "SESSION_NOT_ACTIVE",
    )
}
