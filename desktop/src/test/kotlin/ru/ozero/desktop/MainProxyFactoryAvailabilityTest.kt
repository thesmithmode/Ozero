package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.byedpi.ByeDpiDesktopCapabilities
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.DesktopMasterDnsConfig

internal class MainProxyFactoryAvailabilityTest : MainDesktopActionFixture() {
    override val capabilities = ByeDpiDesktopCapabilities(true, true, true, "")

    @Test
    fun `deferred proxy targets recheck platform compatibility before launching a binary`() {
        saveLocalMasqueProfile()
        with(desktop) {
            profile = SingboxDesktopProfile.parse(cachedSource("Local").profiles.first().profileJson)
            userPreferences = userPreferences.copy(operaServerAddress = "node.example,192.0.2.1:443")
            masterDnsConfig = DesktopMasterDnsConfig("[client]", listOf("192.0.2.1:53"))
            val proxyError = "Desktop proxy runtimes are available on x64 only."
            val expected = mapOf(
                "singbox" to "The bundled sing-box runtime is available on x64 only.",
                "byedpi-singbox" to "Bundled ByeDPI supports x86_64 only",
                "opera" to proxyError,
                "masque" to proxyError,
                "masterdns" to proxyError,
            )
            val factories = expected.keys.map { engine ->
                configuredProxyTargetFactories(setOf(engine), emptySet(), true).single()
            }
            assertEquals(expected.keys.toList(), factories.map { it.engineId })
            val previous = System.setProperty("os.arch", "aarch64")
            try {
                for (factory in factories) {
                    val failure = assertThrows(IllegalArgumentException::class.java) {
                        factory.create().use { error("Unexpected target ${it.engineId}") }
                    }
                    assertEquals(expected.getValue(factory.engineId), failure.message)
                }
            } finally {
                if (previous == null) System.clearProperty("os.arch") else System.setProperty("os.arch", previous)
            }
            assertNull(policyRuntime.currentPolicySession)
            assertNull(activeEngineId)
        }
    }
}
