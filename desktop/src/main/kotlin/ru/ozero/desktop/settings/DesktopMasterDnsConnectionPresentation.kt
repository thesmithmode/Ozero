package ru.ozero.desktop.settings

import ru.ozero.desktop.vpn.core.DesktopVpnController

internal enum class DesktopMasterDnsConnectionAction {
    CONNECT,
    DISCONNECT,
    NONE,
}

internal data class DesktopMasterDnsConnectionPresentation(
    val status: String,
    val action: DesktopMasterDnsConnectionAction,
    val actionLabel: String,
)

internal fun desktopMasterDnsConnectionPresentation(
    state: DesktopVpnController.State,
    sessionStatus: String? = null,
): DesktopMasterDnsConnectionPresentation = when (state) {
    DesktopVpnController.State.STOPPED -> DesktopMasterDnsConnectionPresentation(
        status = "Отключено",
        action = DesktopMasterDnsConnectionAction.CONNECT,
        actionLabel = "Подключить MasterDNS",
    )
    DesktopVpnController.State.STARTING -> DesktopMasterDnsConnectionPresentation(
        status = "Подключение…",
        action = DesktopMasterDnsConnectionAction.NONE,
        actionLabel = "Подключение…",
    )
    DesktopVpnController.State.ACTIVE_UNVERIFIED -> DesktopMasterDnsConnectionPresentation(
        status = "Проверка подключения…",
        action = DesktopMasterDnsConnectionAction.DISCONNECT,
        actionLabel = "Отключить MasterDNS",
    )
    DesktopVpnController.State.VERIFIED -> DesktopMasterDnsConnectionPresentation(
        status = sessionStatus ?: "Подключено; внешний трафик проверен",
        action = DesktopMasterDnsConnectionAction.DISCONNECT,
        actionLabel = "Отключить MasterDNS",
    )
    DesktopVpnController.State.STOPPING -> DesktopMasterDnsConnectionPresentation(
        status = "Отключение…",
        action = DesktopMasterDnsConnectionAction.NONE,
        actionLabel = "Отключение…",
    )
    DesktopVpnController.State.FAILED -> DesktopMasterDnsConnectionPresentation(
        status = "Ошибка соединения",
        action = DesktopMasterDnsConnectionAction.DISCONNECT,
        actionLabel = "Повторить очистку",
    )
}
