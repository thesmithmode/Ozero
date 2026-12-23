package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Runtime
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings

internal class MainGfVpnSecondaryFactoryTest : MainDesktopActionFixture() {
    @Test
    fun `gfVPN secondary target is admitted only on its supported runtime and defers network access`() {
        with(desktop) {
            gfVpnSettings = GfVpnV2Settings(subscriptionUrls = listOf("https://never-fetch.example.invalid/sub"))
            if (!gfVpnController.supported) {
                assertFalse(GFVPN_ENGINE_ID in configuredProxyEngineIds())
                assertThrows(IllegalArgumentException::class.java) {
                    configuredProxyTargetFactories(setOf(GFVPN_ENGINE_ID), emptySet(), true)
                }
                return
            }
            assertTrue(GFVPN_ENGINE_ID in configuredProxyEngineIds())
            val factory = configuredProxyTargetFactories(setOf(GFVPN_ENGINE_ID), emptySet(), true).single()
            assertEquals(GFVPN_ENGINE_ID, factory.engineId)
            assertTrue(
                configuredProxyTargetFactories(
                    setOf(GFVPN_ENGINE_ID), setOf(GFVPN_ENGINE_ID), true
                ).isEmpty()
            )
            val previous = System.setProperty("os.arch", "aarch64")
            try {
                val failure = assertThrows(IllegalStateException::class.java) { factory.create() }
                assertEquals(GfVpnV2Runtime.UNSUPPORTED_MESSAGE, failure.message)
            } finally {
                if (previous == null) System.clearProperty("os.arch") else System.setProperty("os.arch", previous)
            }
            assertNull(policyRuntime.currentPolicySession)
        }
    }
}
