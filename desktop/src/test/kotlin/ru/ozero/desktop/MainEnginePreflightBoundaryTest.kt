package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import ru.ozero.desktop.engines.opera.OperaDesktopConfig
import ru.ozero.desktop.engines.opera.OperaDesktopRegion
import ru.ozero.desktop.engines.opera.OperaDesktopSelection
import ru.ozero.desktop.settings.DesktopConnectionDiagnostics
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.masque.MasqueProfile
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.DesktopByeDpiHostsMode
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.settings.DesktopMasqueSettings

internal class MainEnginePreflightBoundaryTest : MainDesktopActionFixture() {
    @Test
    fun `automatic Opera is available without a manually pinned address or native startup`() {
        with(desktop) {
            userPreferences = userPreferences.copy(operaServerAddress = null)
            assertNull(karingStartupSetupFailure("OPERA"))
            assertTrue(desktopEngineAvailable("OPERA"))
            assertNull(manualEngineSetupMessage("OPERA"))
            val input = operaPolicyInput()
            assertTrue(input.upstreamHosts.isEmpty())
            assertNull(OperaDesktopConfig.parse(input.configJson).serverAddress)
            assertTrue("opera" in configuredProxyEngineIds())
            assertEquals(
                listOf("opera"),
                configuredProxyTargetFactories(setOf("opera"), emptySet(), false).map { it.engineId },
            )
        }
    }

    @Test
    fun `next Opera startup uses the saved mode and reports sanitized failures`() {
        with(desktop) {
            val updated = userPreferences.copy(
                operaRegion = "AS",
                operaSelection = "RANDOM",
                operaServerAddress = null,
            )
            assertTrue(savePreferenceChange({ updated }, "Не удалось сохранить настройки Opera Proxy."))
            userPreferences = preferencesStore.load()
            val input = operaPolicyInput()
            val config = OperaDesktopConfig.parse(input.configJson)
            assertEquals(OperaDesktopRegion.AS, config.region)
            assertEquals(OperaDesktopSelection.RANDOM, config.selection)
            assertNull(config.serverAddress)
            assertTrue(input.upstreamHosts.isEmpty())
            val message = DesktopConnectionDiagnostics.sanitizeFailure(
                IllegalStateException("Opera failure token=synthetic-secret"), "fallback",
            )
            assertEquals("Не удалось запустить Opera. Подробности доступны в журнале.", message)
            assertTrue("synthetic-secret" !in message)
        }
    }

    @Test
    fun `configured Opera and MASQUE pass preflight without opening a connection`() {
        with(desktop) {
            userPreferences = userPreferences.copy(operaServerAddress = "node.example,192.0.2.1:443")
            assertNull(karingStartupSetupFailure("OPERA"))
            val profile = MasqueProfile.parse(
                """{"private_key":"synthetic-private-key","endpoint_pub_key":"synthetic-public-key",""" +
                    """"endpoint_v4":"192.0.2.1","ipv4":"172.16.0.2",""" +
                    """"ipv6":"2001:db8::2","id":"synthetic-account","access_token":"synthetic-access-token"}""",
            )
            masqueSettings = DesktopMasqueSettings(profile = profile)
            assertNull(karingStartupSetupFailure("MASQUE"))
        }
    }

    @Test
    fun `standalone ByeDPI reports unavailable capability before validating settings`() {
        with(desktop) {
            byeDpiSettings = DesktopByeDpiSettings(hostsMode = DesktopByeDpiHostsMode.WHITELIST)
            assertEquals("Offline ByeDPI", karingStartupSetupFailure("BYEDPI"))
        }
    }

    @Test
    fun `singbox preflight rejects missing or malformed chain wrappers`() {
        val group = cachedSource("Chain")
        val selected = group.profiles.first()
        val wrapper = group.profiles.last()
        with(desktop) {
            profile = SingboxDesktopProfile.parse(selected.profileJson)
            subscriptionGroups = listOf(group.copy(profiles = listOf(selected)))
            userPreferences = userPreferences.copy(
                lastEngineId = "singbox",
                selectedServerId = "sb-${selected.id}",
                singboxSelectionId = "sb-${selected.id}",
                singboxChainProfileIds = listOf(wrapper.id),
            )
            assertEquals(
                "Обновите подписку: один из узлов цепочки больше недоступен.",
                karingStartupSetupFailure("SINGBOX"),
            )
            subscriptionGroups = listOf(group.copy(profiles = listOf(selected, wrapper.copy(profileJson = "{}"))))
            assertEquals(
                "Не удалось собрать цепочку sing-box из выбранных профилей.",
                karingStartupSetupFailure("SINGBOX"),
            )
        }
    }
}

internal class MainByeDpiPreflightBoundaryTest : MainDesktopActionFixture() {
    override val capabilities = ru.ozero.desktop.engines.byedpi.ByeDpiDesktopCapabilities(
        true, true, true, "Available",
    )

    @Test
    fun `available ByeDPI validates settings before starting`() {
        with(desktop) {
            byeDpiSettings = DesktopByeDpiSettings(hostsMode = DesktopByeDpiHostsMode.WHITELIST)
            assertEquals("Параметры ByeDPI некорректны.", karingStartupSetupFailure("BYEDPI"))
            byeDpiSettings = DesktopByeDpiSettings()
            assertNull(karingStartupSetupFailure("BYEDPI"))
        }
    }
}
