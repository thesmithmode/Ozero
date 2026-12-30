package ru.ozero.desktop.engines.singbox

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopSingboxShareLinkImporter
import ru.ozero.desktop.vpn.core.DesktopLocalProxyRuntime
import ru.ozero.desktop.vpn.core.DesktopLoopbackOnlyProxyEngine
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.singboxconfig.LocalProxySession
import ru.ozero.singboxfmt.LocalProxyBean

internal class DesktopManualProxyCleanupTest {
    @Test
    fun `interrupted close retains both failures and retries both resources only once`() {
        val events = mutableListOf<String>()
        val bridgeError = IllegalStateException("bridge")
        val upstreamError = IllegalStateException("upstream")
        var fail = true
        val upstream = object : LocalProxySession {
            override val port = 9050
            override suspend fun start(bean: LocalProxyBean) = port
            override fun isReady() = true
            override suspend fun verifyRoute(socksPort: Int) = true
            override suspend fun stop() {
                events.add("upstream")
                if (fail) throw upstreamError
            }
        }
        val engine = object : DesktopLoopbackOnlyProxyEngine {
            override val id = "singbox"
            override fun start(configJson: String) = ProxyEngineSession("127.0.0.1", 10818) {
                events.add("bridge")
                if (fail) throw bridgeError
            }
        }
        val runtime = DesktopManualProxyRuntime({ upstream }) { DesktopLocalProxyRuntime.start(engine, it) }
        val profile = DesktopSingboxShareLinkImporter.parse("""{"type":"tor","port":9050}""").profiles.single().profile
        runtime.start(profile)
        Thread.currentThread().interrupt()
        try {
            val error = assertThrows(IllegalStateException::class.java) { runtime.close() }
            assertTrue(Thread.currentThread().isInterrupted)
            assertSame(bridgeError, error)
            assertSame(upstreamError, error.suppressed.single())
            assertFalse(runtime.isAlive())
        } finally {
            Thread.interrupted()
        }
        fail = false
        runtime.close()
        runtime.close()
        assertEquals(listOf("bridge", "upstream", "bridge", "upstream"), events)
    }
}
