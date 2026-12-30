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
    @Test
    fun `failed preparation retains cleanup failure as suppressed`() {
        val original = IllegalStateException("prepare")
        val cleanup = IllegalStateException("cleanup")
        val thrown = assertThrows(IllegalStateException::class.java) {
            cleanupGfVpnOnFailure({ throw cleanup }) { throw original }
        }
        assertTrue(thrown === original)
        assertEquals(listOf(cleanup), thrown.suppressed.toList())
    }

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
    fun failedEngineConstructionRemovesWorkspace() {
        var workspace: Path? = null
        val runtime = GfVpnV2Runtime(
            { ByteArrayInputStream(byteArrayOf(1)) },
            { Files.createTempDirectory(tempDir, "failed-").also { workspace = it } },
            "Linux", "amd64",
        )
        assertThrows(IllegalArgumentException::class.java) {
            runtime.createEngine(mapOf("node.example" to listOf("not-an-ip")), ipv6Enabled = false)
        }
        assertTrue(workspace != null)
        assertFalse(Files.exists(workspace!!))
    }

    @Test
    fun linuxAndWindowsX64AreSupportedWhenBundledRuntimesExist() {
        val present = { _: String -> ByteArrayInputStream(byteArrayOf(1)) }
        assertTrue(runtime(present).supported)
        assertTrue(runtime(present, arch = "x86_64").supported)
        assertTrue(runtime(present, os = "Windows 11").supported)
        assertFalse(runtime({ null }, os = "Windows 11").supported)
        assertFalse(runtime({ null }, arch = "aarch64").supported)
        val failure = assertThrows(UnsupportedOperationException::class.java) {
            runtime(present, os = "Mac OS X").createEngine()
        }
        assertEquals(GfVpnV2Runtime.UNSUPPORTED_MESSAGE, failure.message)
        val bundled = GfVpnV2Runtime.bundled()
        assertEquals(GfVpnRuntimeKind.entries.any(bundled::hasRuntime), bundled.supported)
    }

    @Test
    fun windowsRuntimeSelectsWindowsResourcesAndStagesExecutables() {
        val opened = mutableListOf<String>()
        val runtime = runtime(
            { resource ->
                opened += resource
                ByteArrayInputStream(byteArrayOf(1, 2, 3))
            },
            os = "Windows 11",
        )
        val workspace = Files.createTempDirectory(tempDir, "windows-stage-")
        GfVpnRuntimeKind.entries.forEach { kind ->
            val path = runtime.stageForTesting(kind, workspace)
            assertTrue(path != null && Files.isExecutable(path))
        }
        assertTrue(opened.all { "/windows-x86_64/" in it })
        assertTrue(opened.any { it.endsWith("xray.exe") })
        assertTrue(opened.any { it.endsWith("hysteria.exe") })
        assertTrue(opened.any { it.endsWith("sing-box.exe") })
    }

    @Test
    fun failedCompanionCopyRollsBackExecutableAndCanBeRetried() {
        val workspace = Files.createTempDirectory(tempDir, "stage-retry-")
        var failLibrary = true
        val staged = runtime({ resource ->
            if (resource.endsWith("libcronet.so") && failLibrary) {
                throw java.io.IOException("temporary resource failure")
            }
            ByteArrayInputStream(byteArrayOf(1, 2, 3))
        })
        assertThrows(java.io.IOException::class.java) {
            staged.stageForTesting(GfVpnRuntimeKind.SINGBOX, workspace)
        }
        assertFalse(Files.exists(workspace.resolve("sing-box")))
        assertFalse(Files.exists(workspace.resolve("libcronet.so")))
        failLibrary = false
        assertEquals(workspace.resolve("sing-box"), staged.stageForTesting(GfVpnRuntimeKind.SINGBOX, workspace))
        assertTrue(Files.isRegularFile(workspace.resolve("libcronet.so")))
    }

    @Test
    fun failedSourceCloseRollsBackAndExistingRuntimeIsNeverDeleted() {
        val workspace = Files.createTempDirectory(tempDir, "stage-close-")
        val target = workspace.resolve("xray")
        val failedClose = runtime({
            object : ByteArrayInputStream(byteArrayOf(1)) {
                override fun close() {
                    throw java.io.IOException("close failed")
                }
            }
        })
        assertThrows(java.io.IOException::class.java) { failedClose.stageForTesting(GfVpnRuntimeKind.XRAY, workspace) }
        assertFalse(Files.exists(target))
        Files.write(target, byteArrayOf(42))
        val normal = runtime({ ByteArrayInputStream(byteArrayOf(1)) })
        assertThrows(java.nio.file.FileAlreadyExistsException::class.java) {
            normal.stageForTesting(GfVpnRuntimeKind.XRAY, workspace)
        }
        assertArrayEquals(byteArrayOf(42), Files.readAllBytes(target))
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.WINDOWS)
    fun windowsWorkspaceAclIsOwnerOnlyAndInherited() {
        val directory = Files.createTempDirectory(tempDir, "gfvpn-acl-")
        secureGfVpnDirectory(directory)
        val view = Files.getFileAttributeView(directory, java.nio.file.attribute.AclFileAttributeView::class.java)
        val owner = Files.getOwner(directory)
        val allowed = view.acl.filter { it.type() == java.nio.file.attribute.AclEntryType.ALLOW }
        assertTrue(allowed.isNotEmpty())
        assertTrue(allowed.all { it.principal() == owner })
        assertTrue(
            allowed.any {
                java.nio.file.attribute.AclEntryPermission.EXECUTE in it.permissions() &&
                    java.nio.file.attribute.AclEntryFlag.FILE_INHERIT in it.flags() &&
                    java.nio.file.attribute.AclEntryFlag.DIRECTORY_INHERIT in it.flags()
            },
        )
        val child = Files.createFile(directory.resolve("child"))
        val childAcl = Files.getFileAttributeView(child, java.nio.file.attribute.AclFileAttributeView::class.java)
        assertTrue(
            childAcl.acl.none {
                it.type() == java.nio.file.attribute.AclEntryType.ALLOW && it.principal() != owner
            }
        )
    }

    @Test
    fun missingOrEmptyPackagedRuntimesAreNotAdvertisedOrStaged() {
        for (opener in listOf<(String) -> java.io.InputStream?>(
            { null }, { ByteArrayInputStream(ByteArray(0)) }, { throw java.io.IOException("Unreadable resource") },
        )) {
            val runtime = GfVpnV2Runtime(
                opener, { error("No available transport must not allocate a workspace") }, "Linux", "amd64",
            )
            assertFalse(runtime.supported)
            GfVpnRuntimeKind.entries.forEach { assertFalse(runtime.hasRuntime(it)) }
            val error = assertThrows(IllegalStateException::class.java) { runtime.createEngine() }
            assertEquals(GfVpnV2Runtime.MISSING_RUNTIME_MESSAGE, error.message)
        }
        val checked = mutableListOf<String>()
        val partial = runtime({ resource ->
            checked += resource
            if (resource.endsWith("xray")) ByteArrayInputStream(byteArrayOf(1)) else null
        })
        assertTrue(partial.supported)
        assertTrue(partial.hasRuntime(GfVpnRuntimeKind.XRAY))
        assertFalse(partial.hasRuntime(GfVpnRuntimeKind.HYSTERIA))
        assertFalse(partial.hasRuntime(GfVpnRuntimeKind.SINGBOX))
        assertEquals(3, checked.size)
        assertEquals(3, checked.distinct().size)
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
        val missing = runtime({ resource ->
            if (resource.endsWith("hysteria")) ByteArrayInputStream(byteArrayOf(1)) else null
        }).createEngine()
        val noRuntime = assertThrows(IllegalStateException::class.java) {
            missing.start(GfVpnV2Engine.configJson(listOf(link)))
        }
        assertTrue(noRuntime.message!!.contains("отсутствует"), noRuntime.message)
        missing.close()
        val empty = runtime({ resource ->
            ByteArrayInputStream(if (resource.endsWith("hysteria")) byteArrayOf(1) else ByteArray(0))
        }).createEngine()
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
               "outbounds":[{"protocol":"freedom",
               "settings":{"finalRules":[{"action":"allow","ip":["127.0.0.0/8"]}]}}]}""",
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
