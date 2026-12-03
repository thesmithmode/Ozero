package ru.ozero.desktop.vpn.core

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopProxyEngineFactoryRuntimeTest {
    private fun proxyWorkspaces(): Set<Path> =
        Files.list(Path.of(System.getProperty("java.io.tmpdir"))).use { paths ->
            paths.filter { it.fileName.toString().startsWith("ozero-desktop-proxy-") }.toList().toSet()
        }

    @Test
    fun `factory exposes only the packaged proxy engines`() {
        assertEquals(
            setOf(
                DesktopProxyEngineFactory.MASQUE_ID,
                DesktopProxyEngineFactory.MASTER_DNS_ID,
                DesktopProxyEngineFactory.OPERA_ID,
            ),
            DesktopProxyEngineFactory.supportedEngineIds(),
        )
        assertThrows(IllegalArgumentException::class.java) { DesktopProxyEngineFactory.create("WARP") }
    }

    @Test
    fun `masque registration requires explicit terms acceptance`() {
        val failure = assertThrows(IllegalArgumentException::class.java) {
            DesktopProxyEngineFactory.registerMasque(acceptedTerms = false)
        }
        assertEquals("Cloudflare terms must be accepted explicitly", failure.message)
    }

    @Test
    fun `every engine either extracts its staged runtime or fails without leaking a workspace`() {
        val before = proxyWorkspaces()
        for (engineId in DesktopProxyEngineFactory.supportedEngineIds()) {
            val engine = try {
                DesktopProxyEngineFactory.create(engineId)
            } catch (missing: IOException) {
                assertTrue(
                    missing.message == "A required desktop proxy runtime is missing from the package." ||
                        missing.message == "A required desktop proxy runtime is empty.",
                    missing.message,
                )
                assertEquals(before, proxyWorkspaces(), "$engineId must remove its workspace after a failure")
                continue
            }
            val created = proxyWorkspaces() - before
            assertEquals(1, created.size, "$engineId must stage into one private workspace")
            if (engineId == DesktopProxyEngineFactory.MASTER_DNS_ID) {
                assertThrows(IllegalArgumentException::class.java) { engine.start("{\"unexpected\":true}") }
                assertThrows(IllegalArgumentException::class.java) {
                    engine.start("{\"configToml\":1,\"resolvers\":[],\"socksPort\":1080}")
                }
            }
            (engine as AutoCloseable).close()
            assertEquals(before, proxyWorkspaces(), "$engineId must delete its workspace on close")
        }
    }
}
