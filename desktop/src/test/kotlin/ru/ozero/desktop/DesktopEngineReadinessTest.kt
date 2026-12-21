package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopEngineOption

class DesktopEngineReadinessTest {
    @Test
    fun `unavailable reasons preserve requested order and skip blank prerequisites`() {
        val readiness = DesktopEngineReadiness(byeDpiUnavailableReason = "  ")
        val fallback = "Нет доступного протокола: включите или настройте хотя бы один движок " +
            "в настройках."
        val opera = "Добавьте адрес сервера Opera Proxy в настройках движка."
        val fptn = "Импортируйте токен FPTN и выберите сервер в настройках движка."
        assertEquals(fallback, readiness.unavailableReason(listOf("WARP", "BYEDPI", "unknown"), " "))
        assertEquals(opera, readiness.unavailableReason(listOf("BYEDPI", "OPERA", "FPTN"), ""))
        assertEquals(fptn, readiness.unavailableReason(listOf("FPTN", "OPERA"), ""))
        assertEquals(
            "WARP helper missing",
            readiness.unavailableReason(listOf("WARP", "OPERA"), "WARP helper missing"),
        )
        assertEquals(opera, readiness.unavailableReason(listOf("WARP", "OPERA"), ""))
        assertEquals(
            "ByeDPI helper missing",
            readiness.copy(byeDpiUnavailableReason = "ByeDPI helper missing")
                .unavailableReason(listOf("BYEDPI", "FPTN"), ""),
        )
        assertEquals(
            null,
            readiness.copy(warpSupported = true).unavailableReason(listOf("OPERA", "WARP"), "missing"),
        )
        assertEquals(null, readiness.copy(byeDpiSupported = true).unavailableReason(listOf("FPTN", "BYEDPI"), ""))
    }

    @Test
    fun `each configured engine suppresses only its own setup guidance`() {
        val configured = DesktopEngineReadiness(
            singboxConfigured = true,
            operaConfigured = true,
            masqueConfigured = true,
            masterDnsConfigured = true,
            fptnConfigured = true,
            gfVpnSupported = true,
            gfVpnConfigured = true,
        )
        listOf("SINGBOX", "OPERA", "MASQUE", "MASTERDNS", "FPTN", "GFVPN").forEach { id ->
            assertEquals(true, configured.isAvailable(id), id)
            assertEquals(null, configured.setupMessage(id), id)
        }
        val unsupported = configured.copy(gfVpnSupported = false)
        assertEquals(false, unsupported.isAvailable("GFVPN"))
        assertEquals(null, unsupported.setupMessage("GFVPN"))
        assertEquals(false, unsupported.isSupported("unknown"))
    }

    @Test
    fun `availability maps each configured desktop engine independently`() {
        val readiness = DesktopEngineReadiness(
            warpSupported = true,
            byeDpiSupported = true,
            singboxConfigured = true,
            operaConfigured = true,
            masqueConfigured = true,
            masterDnsConfigured = true,
            fptnConfigured = true,
            urNetworkSupported = true,
        )

        DesktopEngineOption.entries.forEach { engine ->
            assertEquals(
                engine !in setOf(DesktopEngineOption.GFVPN, DesktopEngineOption.TGWSS),
                readiness.isAvailable(engine.name),
                engine.name,
            )
        }
        assertEquals(false, readiness.isAvailable("unknown"))
    }

    @Test
    fun `support keeps platform engines and unavailable desktop engines distinct`() {
        val unsupportedPlatform = DesktopEngineReadiness()
        val expectedSupported = setOf(
            DesktopEngineOption.SINGBOX.name,
            DesktopEngineOption.OPERA.name,
            DesktopEngineOption.MASQUE.name,
            DesktopEngineOption.MASTERDNS.name,
            DesktopEngineOption.FPTN.name,
        )
        DesktopEngineOption.entries.forEach { engine ->
            assertEquals(engine.name in expectedSupported, unsupportedPlatform.isSupported(engine.name), engine.name)
        }
        assertEquals(false, unsupportedPlatform.isSupported("unknown"))

        val platformSupported = DesktopEngineReadiness(
            warpSupported = true,
            byeDpiSupported = true,
            urNetworkSupported = true,
        )
        listOf(DesktopEngineOption.WARP, DesktopEngineOption.BYEDPI, DesktopEngineOption.URNETWORK)
            .forEach { assertEquals(true, platformSupported.isSupported(it.name), it.name) }
        assertEquals(false, platformSupported.isSupported(DesktopEngineOption.GFVPN.name))
        assertEquals(false, platformSupported.isSupported(DesktopEngineOption.TGWSS.name))
    }

    @Test
    fun `setup guidance is only shown for supported engines missing configuration`() {
        val expected = mapOf(
            DesktopEngineOption.SINGBOX.name to "Импортируйте или выберите профиль Sing-box в его настройках.",
            DesktopEngineOption.OPERA.name to "Добавьте адрес сервера Opera Proxy в настройках движка.",
            DesktopEngineOption.MASQUE.name to "Добавьте профиль WARP 2 (MASQUE) в настройках движка.",
            DesktopEngineOption.MASTERDNS.name to "Настройте конфигурацию и резолверы MasterDNS.",
            DesktopEngineOption.FPTN.name to "Импортируйте токен FPTN и выберите сервер в настройках движка.",
        )
        val unconfigured = DesktopEngineReadiness()
        DesktopEngineOption.entries.forEach { engine ->
            assertEquals(expected[engine.name], unconfigured.setupMessage(engine.name), engine.name)
        }
        assertEquals(null, unconfigured.setupMessage("unknown"))

        val configured = unconfigured.copy(singboxConfigured = true)
        assertEquals(null, configured.setupMessage(DesktopEngineOption.SINGBOX.name))
        assertEquals(null, configured.setupMessage(DesktopEngineOption.WARP.name))
        assertEquals(null, configured.setupMessage(DesktopEngineOption.GFVPN.name))
        assertEquals(null, configured.setupMessage(DesktopEngineOption.TGWSS.name))
    }

    @Test
    fun `gfvpn v2 is supported on its runtime platform and available only with configured servers`() {
        val unsupported = DesktopEngineReadiness(gfVpnConfigured = true)
        assertEquals(false, unsupported.isSupported(DesktopEngineOption.GFVPN.name))
        assertEquals(false, unsupported.isAvailable(DesktopEngineOption.GFVPN.name))
        assertEquals(null, unsupported.setupMessage(DesktopEngineOption.GFVPN.name))

        val empty = DesktopEngineReadiness(gfVpnSupported = true)
        assertEquals(true, empty.isSupported(DesktopEngineOption.GFVPN.name))
        assertEquals(false, empty.isAvailable(DesktopEngineOption.GFVPN.name))
        val setup = "Добавьте ссылку на сервер или подписку в настройках gfVPN."
        assertEquals(setup, empty.setupMessage(DesktopEngineOption.GFVPN.name))
        assertEquals(setup, empty.unavailableReason(listOf("GFVPN"), "x"))

        val ready = empty.copy(gfVpnConfigured = true)
        assertEquals(true, ready.isAvailable(DesktopEngineOption.GFVPN.name))
        assertEquals(null, ready.setupMessage(DesktopEngineOption.GFVPN.name))
        assertEquals(null, ready.unavailableReason(listOf("GFVPN"), "x"))
    }

    @Test
    fun `unavailable ByeDPI reports its prerequisite without changing availability`() {
        val readiness = DesktopEngineReadiness(byeDpiUnavailableReason = DesktopUiText.byeDpiLinuxPrerequisite)
        assertEquals(false, readiness.isAvailable("BYEDPI"))
        assertEquals(
            DesktopUiText.byeDpiLinuxPrerequisite,
            readiness.unavailableReason(listOf("BYEDPI"), "x"),
        )
        assertEquals(null, readiness.copy(byeDpiSupported = true).unavailableReason(listOf("BYEDPI"), "x"))
        assertEquals(
            null,
            readiness.copy(operaConfigured = true).unavailableReason(listOf("BYEDPI", "OPERA"), "x"),
        )
        assertEquals(
            "Импортируйте или выберите профиль Sing-box в его настройках.",
            readiness.unavailableReason(listOf("SINGBOX", "BYEDPI"), "x"),
        )
        assertEquals(
            "Нет доступного протокола: включите или настройте хотя бы один движок в настройках.",
            readiness.copy(byeDpiUnavailableReason = " ").unavailableReason(listOf("BYEDPI"), "x"),
        )
    }

    @Test
    fun `unavailable reason names the first blocker of the selected engines`() {
        val none = DesktopEngineReadiness()
        assertEquals(
            "Не найден сетевой помощник",
            none.unavailableReason(listOf("WARP", "SINGBOX"), "Не найден сетевой помощник"),
        )
        assertEquals(
            "Импортируйте или выберите профиль Sing-box в его настройках.",
            none.unavailableReason(listOf("WARP", "SINGBOX"), " "),
        )
        assertEquals(
            "Нет доступного протокола: включите или настройте хотя бы один движок в настройках.",
            none.unavailableReason(listOf("GFVPN", "BYEDPI"), "x"),
        )
        assertEquals(
            "Нет доступного протокола: включите или настройте хотя бы один движок в настройках.",
            none.unavailableReason(emptyList(), "x"),
        )
        assertEquals(
            null,
            DesktopEngineReadiness(operaConfigured = true).unavailableReason(listOf("WARP", "OPERA"), "x"),
        )
    }
}
