package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopVpnController

class DesktopMasterDnsConnectionPresentationTest {
    @Test
    fun `maps every tunnel state to an accurate status and action`() {
        val expected = mapOf(
            DesktopVpnController.State.STOPPED to DesktopMasterDnsConnectionPresentation(
                status = "Отключено",
                action = DesktopMasterDnsConnectionAction.CONNECT,
                actionLabel = "Подключить MasterDNS",
            ),
            DesktopVpnController.State.STARTING to DesktopMasterDnsConnectionPresentation(
                status = "Подключение…",
                action = DesktopMasterDnsConnectionAction.NONE,
                actionLabel = "Подключение…",
            ),
            DesktopVpnController.State.ACTIVE_UNVERIFIED to DesktopMasterDnsConnectionPresentation(
                status = "Проверка подключения…",
                action = DesktopMasterDnsConnectionAction.DISCONNECT,
                actionLabel = "Отключить MasterDNS",
            ),
            DesktopVpnController.State.VERIFIED to DesktopMasterDnsConnectionPresentation(
                status = "Подключено; внешний трафик проверен",
                action = DesktopMasterDnsConnectionAction.DISCONNECT,
                actionLabel = "Отключить MasterDNS",
            ),
            DesktopVpnController.State.STOPPING to DesktopMasterDnsConnectionPresentation(
                status = "Отключение…",
                action = DesktopMasterDnsConnectionAction.NONE,
                actionLabel = "Отключение…",
            ),
            DesktopVpnController.State.FAILED to DesktopMasterDnsConnectionPresentation(
                status = "Ошибка соединения",
                action = DesktopMasterDnsConnectionAction.DISCONNECT,
                actionLabel = "Повторить очистку",
            ),
        )

        expected.forEach { (state, presentation) ->
            assertEquals(presentation, desktopMasterDnsConnectionPresentation(state))
        }
    }
}
