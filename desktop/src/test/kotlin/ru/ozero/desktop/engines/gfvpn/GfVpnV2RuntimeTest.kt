package ru.ozero.desktop.engines.gfvpn

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.UUID
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class GfVpnV2RuntimeTest {
    @TempDir
    lateinit var tempDir: Path

    private val support = GfVpnE2eSupport()

    @AfterEach
    fun tearDown() = support.close()

    private fun runtime(
        opener: (String) -> java.io.InputStream?,
        os: String = "Linux",
        arch: String = "amd64",
        maxBytes: Long = GfVpnV2Runtime.MAX_RUNTIME_BYTES,
    ) = GfVpnV2Runtime(opener, { Files.createTempDirectory(tempDir, "ws-") }, os, arch, maxBytes)

    @Test
    fun onlyLinuxX64IsSupported() {
        assertTrue(runtime({ null }).supported)
        assertTrue(runtime({ null }, arch = "x86_64").supported)
        assertFalse(runtime({ null }, os = "Windows 11").supported)
        assertFalse(runtime({ null }, arch = "aarch64").supported)
        val failure = assertThrows(UnsupportedOperationException::class.java) {
            runtime({ null }, os = "Mac OS X").createEngine()
        }
        assertEquals(GfVpnV2Runtime.UNSUPPORTED_MESSAGE, failure.message)
        assertTrue(GfVpnV2Runtime.bundled().supported == System.getProperty("os.name").startsWith("Linux"))
    }

    @Test
    fun executableWorkspaceUsesPrivateUserCacheAndRejectsUnsafeDirectory() {
        assumeTrue(Files.getFileStore(tempDir).supportsFileAttributeView("posix"))
        val paths = ru.ozero.desktop.settings.DesktopPaths(
            "Linux",
            tempDir.resolve("home"),
            mapOf("XDG_CACHE_HOME" to tempDir.resolve("cache").toString()),
        )
        val root = paths.runtimeCache()
        assertEquals(tempDir.resolve("cache/ozero/runtime"), root)
        val workspace = GfVpnV2Runtime.createWorkspace(root)
        assertEquals(root, workspace.parent)
        val private = java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")
        assertEquals(private, Files.getPosixFilePermissions(root))
        assertEquals(private, Files.getPosixFilePermissions(workspace))
        Files.setPosixFilePermissions(root, java.nio.file.attribute.PosixFilePermissions.fromString("rwxrwx---"))
        assertThrows(IllegalArgumentException::class.java) { GfVpnV2Runtime.createWorkspace(root) }
        val external = Files.createDirectory(tempDir.resolve("external"))
        val link = root.resolveSibling("untrusted")
        Files.createSymbolicLink(link, external)
        assertThrows(IllegalArgumentException::class.java) { GfVpnV2Runtime.createWorkspace(link) }
        assertTrue(Files.list(external).use { it.findAny().isEmpty })
    }

    @Test
    fun missingEmptyAndOversizedRuntimesFailCleanly() {
        val link = "vless://" + UUID.randomUUID() + "@127.0.0.1:9?type=tcp#x"
        val missing = runtime({ null }).createEngine()
        val noRuntime = assertThrows(IllegalStateException::class.java) {
            missing.start(GfVpnV2Engine.configJson(listOf(link)))
        }
        assertTrue(noRuntime.message!!.contains("отсутствует"), noRuntime.message)
        missing.close()
        val empty = runtime({ ByteArrayInputStream(ByteArray(0)) }).createEngine()
        val emptyFailure = assertThrows(IllegalStateException::class.java) {
            empty.start(GfVpnV2Engine.configJson(listOf(link)))
        }
        assertTrue(emptyFailure.message!!.contains("ошибка запуска runtime"))
        empty.close()
        val large = runtime({ ByteArrayInputStream(ByteArray(64)) }, maxBytes = 8).createEngine()
        assertThrows(IllegalStateException::class.java) { large.start(GfVpnV2Engine.configJson(listOf(link))) }
        large.close()
        large.close()
        Files.list(tempDir).use { assertEquals(0L, it.count()) }
    }

    @Test
    fun stagedRuntimeCarriesRealTrafficThroughParentBoundXray() {
        val xray = GfVpnRuntimeConfigsTest.binary("ozero.gfvpn.xray", "xray")
        assumeTrue(xray != null, "Xray runtime is staged only on Linux x64")
        val resources = Paths.get("src/main/resources").toAbsolutePath()
        val echo = support.startEcho()
        val staged = runtime({ resource ->
            resources.resolve(resource.removePrefix("/")).takeIf(Files::isRegularFile)?.let(Files::newInputStream)
        }).createEngine(trafficProbe = support.localTrafficProbe(echo))
        support.register(staged)
        assertEquals("GFVPN", staged.id)
        val uuid = UUID.randomUUID().toString()
        val serverPort = support.freePort()
        Files.writeString(
            tempDir.resolve("server.json"),
            """{"inbounds":[{"listen":"127.0.0.1","port":$serverPort,"protocol":"vless",
               "settings":{"clients":[{"id":"$uuid"}],"decryption":"none"}}],
               "outbounds":[{"protocol":"freedom","settings":{"finalRules":[{"action":"allow","ip":["127.0.0.0/8"]}]}}]}""",
        )
        support.startProcess(listOf(xray.toString(), "run", "-c", "server.json"), tempDir.resolve("s.log"), tempDir) {
            support.tcpOpen(serverPort)
        }
        val session = staged.start(GfVpnV2Engine.configJson(listOf("vless://$uuid@127.0.0.1:$serverPort?type=tcp#R")))
        support.register(session)
        val payload = ("staged-" + UUID.randomUUID()).toByteArray(StandardCharsets.UTF_8)
        assertArrayEquals(payload, support.socksRoundTrip(session.port, session.socksCredentials!!, echo, payload))
        assertEquals("R", staged.engine.activeNode?.name)
        val candidates = listOf("127.0.0.1") + (1..130).map { "198.51.100.$it" }
        assertEquals(listOf("127.0.0.1"), staged.engine.policyUpstreamHosts(candidates))
        assertThrows(IllegalArgumentException::class.java) {
            staged.engine.policyUpstreamHosts(listOf("198.51.100.7"))
        }
        session.close()
        assertThrows(IllegalStateException::class.java) { staged.engine.policyUpstreamHosts(candidates) }
    }
}
