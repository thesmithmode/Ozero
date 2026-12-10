package ru.ozero.desktop.engines.warp

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class UrlConnectionWarpRegistrationTransportTest {
    @Test
    fun `production transport returns failures for malformed and non-HTTPS targets`() = runTest {
        val transport = productionTransport()

        val malformed = transport.postJson("not a URI", "{}", "test-agent")
        val insecure = transport.postJson("http://127.0.0.1/api/warp", "{}", "test-agent")
        val missingHost = transport.postJson("https:/api/warp", "{}", "test-agent")

        assertTrue(malformed.isFailure)
        assertTrue(insecure.isFailure)
        assertTrue(missingHost.isFailure)
        assertEquals("WARP registration requires an HTTPS mirror", insecure.exceptionOrNull()?.message)
        assertEquals("WARP registration requires an HTTPS mirror", missingHost.exceptionOrNull()?.message)
    }

    private fun productionTransport(): DesktopWarpRegistrationTransport {
        val type = Class.forName("ru.ozero.desktop.engines.warp.UrlConnectionWarpRegistrationTransport")
        val constructor = type.getDeclaredConstructor().apply { isAccessible = true }
        return constructor.newInstance() as DesktopWarpRegistrationTransport
    }
}
