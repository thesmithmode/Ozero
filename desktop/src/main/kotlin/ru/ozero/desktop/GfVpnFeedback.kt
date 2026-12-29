package ru.ozero.desktop

import ru.ozero.desktop.engines.gfvpn.GfVpnRefreshError
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Runtime
import ru.ozero.desktop.settings.DesktopGfVpnController

internal fun DesktopLocalizedMessageState.setGfVpnErrors(errors: List<GfVpnRefreshError>) {
    if (errors.isEmpty()) {
        value = null
    } else {
        setParts(DesktopMessageParts(errors.map { it.messagePart() }, separator = "; "))
    }
}

private fun GfVpnRefreshError.messagePart(): DesktopMessagePart = when (this) {
    is GfVpnRefreshError.InvalidAddress -> DesktopMessagePart("desktop_engine_gfvpn_invalid", index)
    is GfVpnRefreshError.HttpsRequired -> DesktopMessagePart("desktop_engine_gfvpn_https", index)
    is GfVpnRefreshError.Subscription -> DesktopMessagePart("desktop_engine_gfvpn_subscription", index)
    GfVpnRefreshError.Backend -> DesktopMessagePart("desktop_engine_gfvpn_backend")
    is GfVpnRefreshError.CacheLimit -> DesktopMessagePart("desktop_engine_gfvpn_cache", dropped)
}

private val gfVpnStartResources = mapOf(
    DesktopGfVpnController.MISSING_NODES_MESSAGE to "desktop_engine_gfvpn_missing",
    GfVpnV2Runtime.UNSUPPORTED_MESSAGE to "desktop_gfvpn_unavailable",
    GfVpnV2Runtime.MISSING_RUNTIME_MESSAGE to "gfvpn_missing",
    "Runtime gfVPN для выбранных серверов отсутствует в пакете." to "gfvpn_missing",
    "Не удалось подготовить runtime gfVPN." to "gfvpn_missing",
    "Не удалось загрузить серверы gfVPN. Проверьте подписку и сеть." to "desktop_engine_gfvpn_servers",
    "Нет доступных адресов серверов gfVPN." to "desktop_engine_gfvpn_addresses",
    "Нет доступных серверов gfVPN для запуска." to "desktop_engine_gfvpn_empty",
    "Добавьте пакет Cyberportal для режима белого списка." to "desktop_engine_gfvpn_whitelist",
    "Нет серверов gfVPN для выбранного режима." to "desktop_engine_gfvpn_mode",
    "Нет доступных серверов gfVPN для выбранного режима" to "desktop_engine_gfvpn_mode",
    "Нет серверов gfVPN для выбранного режима IP." to "desktop_engine_gfvpn_ip",
    "Настройки gfVPN изменились. Повторите подключение." to "desktop_engine_gfvpn_changed",
    "Не удалось загрузить выбранные пакеты Cyberportal." to "desktop_engine_gfvpn_load_packs",
    "Не удалось сохранить выбранные пакеты Cyberportal." to "desktop_engine_gfvpn_save_packs",
)

internal fun gfVpnStartResource(message: String): String =
    gfVpnStartResources[message] ?: "desktop_engine_gfvpn_connect"
