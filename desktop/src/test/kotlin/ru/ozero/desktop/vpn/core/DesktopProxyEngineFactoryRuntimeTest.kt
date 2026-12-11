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

    @Test
    fun `runtime target selection covers supported operating systems and x64 aliases`() =
        withHostProperties {
            val platforms = listOf(
                Host("Linux", "amd64"),
                Host("linux", "x86_64"),
                Host("Windows 11", "x64"),
                Host("WINDOWS Server", "AMD64"),
            )
            for (host in platforms) {
                System.setProperty("os.name", host.os)
                System.setProperty("os.arch", host.arch)
                for (engineId in DesktopProxyEngineFactory.supportedEngineIds().sorted()) {
                    val before = proxyWorkspaces()
                    val engine = try {
                        DesktopProxyEngineFactory.create(engineId)
                    } catch (missing: IOException) {
                        assertTrue(
                            missing.message == "A required desktop proxy runtime is missing from the package." ||
                                missing.message == "A required desktop proxy runtime is empty.",
                            "${host.os}/${host.arch}/$engineId: ${missing.message}",
                        )
                        assertEquals(before, proxyWorkspaces(), "$host/$engineId failure must clean the workspace")
                        continue
                    }
                    assertEquals(1, (proxyWorkspaces() - before).size, "$host/$engineId must create one workspace")
                    (engine as AutoCloseable).close()
                    assertEquals(before, proxyWorkspaces(), "$host/$engineId close must clean the workspace")
                }
            }
        }

    @Test
    fun `runtime target rejects unsupported architecture before operating system`() =
        withHostProperties {
            val hosts = listOf(
                Host("Linux", "aarch64"),
                Host("Windows 11", "arm64"),
                Host("Plan 9", "riscv64"),
                Host("", ""),
            )
            for (host in hosts) {
                System.setProperty("os.name", host.os)
                System.setProperty("os.arch", host.arch)
                for (engineId in DesktopProxyEngineFactory.supportedEngineIds()) {
                    val before = proxyWorkspaces()
                    val failure = assertThrows(IllegalArgumentException::class.java) {
                        DesktopProxyEngineFactory.create(engineId)
                    }
                    assertEquals("Desktop proxy runtimes are available on x64 only.", failure.message)
                    assertEquals(before, proxyWorkspaces(), "$host/$engineId must not create a workspace")
                }
            }
        }

    @Test
    fun `runtime target rejects unsupported operating systems for every packaged engine`() =
        withHostProperties {
            val operatingSystems = listOf("macOS", "FreeBSD", "Plan 9", "", "WinNT")
            for (os in operatingSystems) {
                System.setProperty("os.name", os)
                System.setProperty("os.arch", "amd64")
                for (engineId in DesktopProxyEngineFactory.supportedEngineIds()) {
                    val before = proxyWorkspaces()
                    val failure = assertThrows(UnsupportedOperationException::class.java) {
                        DesktopProxyEngineFactory.create(engineId)
                    }
                    assertEquals("Desktop proxy runtimes support Windows and Linux only.", failure.message)
                    assertEquals(before, proxyWorkspaces(), "$os/$engineId must not create a workspace")
                }
            }
        }

    @Test
    fun `accepted masque registration stages then cleans its runtime workspace`() = withHostProperties {
        System.setProperty("os.name", "Linux")
        System.setProperty("os.arch", "amd64")
        val before = proxyWorkspaces()
        try {
            DesktopProxyEngineFactory.registerMasque(acceptedTerms = true)
        } catch (missing: IOException) {
            assertTrue(
                missing.message == "A required desktop proxy runtime is missing from the package." ||
                    missing.message == "A required desktop proxy runtime is empty.",
                missing.message,
            )
        }
        assertEquals(before, proxyWorkspaces(), "registration failure must clean its private workspace")
    }

    private data class Host(val os: String, val arch: String)

    private inline fun <T> withHostProperties(block: () -> T): T = synchronized(System.getProperties()) {
        val properties = System.getProperties()
        val originalOs = properties.getProperty("os.name")
        val originalArch = properties.getProperty("os.arch")
        try {
            block()
        } finally {
            if (originalOs == null) properties.remove("os.name") else properties.setProperty("os.name", originalOs)
            if (originalArch == null) properties.remove("os.arch") else properties.setProperty("os.arch", originalArch)
        }
    }
}
