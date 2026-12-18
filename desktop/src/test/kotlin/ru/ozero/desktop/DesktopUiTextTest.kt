package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

class DesktopUiTextTest {
    @Test
    fun `Linux WARP prerequisite text is loaded in Russian`() {
        assertEquals(
            "Установите пакет Ozero для Debian/Ubuntu, включающий сетевой помощник.",
            DesktopUiText.warpLinuxPackagePrerequisite,
        )
        assertEquals(
            "Для DNS в WARP нужен nftables; если DNS управляет systemd-resolved, Ozero использует его настройки для туннеля.",
            DesktopUiText.warpLinuxDnsPrerequisite,
        )
        assertEquals(
            "В пакете Ozero отсутствуют необходимые файлы среды выполнения AmneziaWG для Linux x64.",
            DesktopUiText.warpLinuxRuntimePrerequisite,
        )
        assertEquals("Устройство Linux TUN недоступно.", DesktopUiText.warpLinuxTunPrerequisite)
    }

    @Test
    fun `Linux ByeDPI prerequisite text is loaded in Russian`() {
        val text = DesktopUiText.byeDpiLinuxPrerequisite

        assertEquals(
            "Для запуска ByeDPI в Linux необходимо установить пакет Ozero с системной средой выполнения и сетевым помощником.",
            text,
        )
        assertFalse(text.contains("requires", ignoreCase = true))
    }
}
