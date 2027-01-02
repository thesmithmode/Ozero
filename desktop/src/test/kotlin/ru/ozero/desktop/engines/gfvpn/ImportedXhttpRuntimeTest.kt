package ru.ozero.desktop.engines.gfvpn

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.singboxfmt.V2RayFmt

class ImportedXhttpRuntimeTest {
    private val id = "b831381d-6324-4d53-ad4f-8cda48b30811"
    private val link = "vless://$id@node.example:443?type=xhttp&security=tls&sni=front.example"

    @Test
    fun unsupportedBeanFailsBeforeStaging(@TempDir temp: Path) {
        var staging = 0
        val engine = GfVpnV2Engine(binaries = {
            staging++
            null
        }, workingRoot = temp)
        val bean = V2RayFmt.parseVLESS(link).apply { flow = "xtls-rprx-vision" }
        assertThrows(IllegalArgumentException::class.java) { engine.startImported(bean) }
        assertEquals(0, staging)
    }

    @Test
    fun startsOnlySelectedBeanAndCleansUpAfterLaunchFailure(@TempDir temp: Path) {
        val binary = Files.writeString(temp.resolve("xray"), "test")
        binary.toFile().setExecutable(true)
        val work = temp.resolve("work")
        var launches = 0
        var config: JSONObject? = null
        val engine = GfVpnV2Engine(
            binaries = { binary },
            workingRoot = work,
            ipv4Hosts = mapOf("node.example" to listOf("192.0.2.10")),
            processStarter = { builder ->
                launches++
                config = JSONObject(Files.readString(Path.of(builder.command().last())))
                throw IOException("launch failed")
            },
        )
        assertThrows(IllegalStateException::class.java) { engine.startImported(V2RayFmt.parseVLESS(link)) }
        assertEquals(1, launches)
        val outbound = config!!.getJSONArray("outbounds").getJSONObject(0)
        val server = outbound.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0)
        assertEquals("192.0.2.10", server.getString("address"))
        assertEquals(id, server.getJSONArray("users").getJSONObject(0).getString("id"))
        assertEquals(
            "front.example",
            outbound.getJSONObject("streamSettings").getJSONObject("tlsSettings").getString("serverName"),
        )
        assertFalse(Files.list(work).use { it.findAny().isPresent })
    }

    @Test
    fun cancellationAfterProcessStartReleasesOnlyOwnedResources(@TempDir temp: Path) {
        val binary = Files.writeString(temp.resolve("xray"), "test")
        binary.toFile().setExecutable(true)
        val work = Files.createDirectory(temp.resolve("work"))
        val foreignFile = Files.writeString(work.resolve("foreign"), "keep")
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { foreignSocket ->
            var launches = 0
            var ownedSocket: ServerSocket? = null
            var ownedDirectory: Path? = null
            var stopped = false
            val engine = GfVpnV2Engine(
                binaries = { binary }, workingRoot = work,
                ipv4Hosts = mapOf("node.example" to listOf("192.0.2.10", "192.0.2.11")),
                processStarter = { builder ->
                    launches++
                    ownedDirectory = builder.directory().toPath()
                    val config = JSONObject(Files.readString(Path.of(builder.command().last())))
                    val port = config.getJSONArray("inbounds").getJSONObject(0).getInt("port")
                    val socket = ServerSocket(port, 1, InetAddress.getByName("127.0.0.1"))
                    ownedSocket = socket
                    val process = object : Process() {
                        override fun getInputStream() = ByteArrayInputStream(byteArrayOf())
                        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
                        override fun getOutputStream() = ByteArrayOutputStream()
                        override fun isAlive() = !stopped
                        override fun exitValue(): Int = if (stopped) 0 else throw IllegalThreadStateException()
                        override fun waitFor(): Int = exitValue()
                        override fun waitFor(timeout: Long, unit: TimeUnit) = stopped
                        override fun destroy() {
                            stopped = true
                            socket.close()
                        }
                    }
                    Thread.currentThread().interrupt()
                    process
                },
            )
            try {
                val failure = assertThrows(IllegalStateException::class.java) {
                    engine.startImported(V2RayFmt.parseVLESS(link))
                }
                assertTrue(failure.message.orEmpty().contains("прерван"))
                assertTrue(Thread.interrupted())
                assertEquals(1, launches)
                assertTrue(stopped)
                assertTrue(checkNotNull(ownedSocket).isClosed)
                assertFalse(Files.exists(checkNotNull(ownedDirectory)))
                assertEquals("keep", Files.readString(foreignFile))
                Socket(foreignSocket.inetAddress, foreignSocket.localPort).use { assertTrue(it.isConnected) }
                assertNull(engine.activeNode)
            } finally {
                Thread.interrupted()
                engine.closeOwnedProcess()
                ownedSocket?.close()
            }
        }
    }

    @Test
    fun missingAdmittedAddressDoesNotLaunch(@TempDir temp: Path) {
        var staging = 0
        val engine = GfVpnV2Engine(binaries = {
            staging++
            null
        }, workingRoot = temp, ipv4Hosts = emptyMap())
        assertThrows(IllegalArgumentException::class.java) { engine.startImported(V2RayFmt.parseVLESS(link)) }
        assertEquals(0, staging)
    }

    @Test
    fun packagedXrayPublishesAuthenticatedSocksAndReleasesResources(@TempDir temp: Path) {
        val xray = GfVpnRuntimeConfigsTest.binary("ozero.gfvpn.xray", "xray")
        assumeTrue(xray != null, "Xray runtime is not staged")
        val work = temp.resolve("work")
        val engine = GfVpnV2Engine(
            binaries = { xray }, workingRoot = work,
            ipv4Hosts = mapOf("node.example" to listOf("192.0.2.10")),
            trafficProbe = { _, _ -> true },
        )
        val session = engine.startImported(V2RayFmt.parseVLESS(link))
        try {
            assertTrue(session.isAlive())
            assertTrue(GfVpnV2Engine.probeAuthenticatedSocks(session.port, session.socksCredentials!!))
            assertEquals(listOf("192.0.2.10"), engine.policyUpstreamHosts(listOf("192.0.2.10")))
        } finally {
            session.close()
        }
        assertNull(engine.activeNode)
        assertFalse(Files.list(work).use { it.findAny().isPresent })
    }

    @EnabledOnOs(OS.LINUX, OS.WINDOWS)
    @ParameterizedTest(name = "cancel packaged Xray after authenticated SOCKS = {0}")
    @ValueSource(booleans = [false, true])
    fun cancellationAfterPackagedXrayStartsStopsProcessAndRemovesDirectory(afterAuth: Boolean, @TempDir temp: Path) {
        val workspace = Files.createDirectory(temp.resolve("runtime"))
        val xray = requireNotNull(GfVpnV2Runtime.bundled().stageForTesting(GfVpnRuntimeKind.XRAY, workspace))
        val work = Files.createDirectory(temp.resolve("work"))
        val sentinel = Files.writeString(work.resolve("other-session"), "untouched")
        var process: Process? = null
        var directory: Path? = null
        var authenticatedPort: Int? = null
        var removal = GfVpnRemovalObservation()
        val engine = GfVpnV2Engine(
            binaries = { xray }, workingRoot = work,
            ipv4Hosts = mapOf("node.example" to listOf("192.0.2.10")),
            processStarter = { builder ->
                directory = builder.directory().toPath()
                removal = GfVpnRemovalObservation()
                val launched = builder.start()
                process = launched
                assertTrue(launched.isAlive)
                if (!afterAuth) Thread.currentThread().interrupt()
                launched
            },
            trafficProbe = { port, credentials ->
                assertTrue(afterAuth)
                assertTrue(GfVpnV2Engine.probeAuthenticatedSocks(port, credentials))
                authenticatedPort = port
                Thread.currentThread().interrupt()
                true
            },
            removeDirectory = { path ->
                if (path == directory) removal.remove(path) else removeGfVpnRuntimeDirectory(path)
            },
        )
        val staged = StagedGfVpnV2Engine(engine, workspace)
        val cleanup = StagedXhttpCleanup(
            staged, xray, workspace,
            childAlive = { process?.isAlive == true },
            fallbackStop = { stopProcessIfAlive(process) },
        )
        cleanup.use {
            val failure = assertThrows(IllegalStateException::class.java) {
                engine.startImported(V2RayFmt.parseVLESS(link))
            }
            val interrupted = Thread.interrupted()
            val removalAtFailure = removal.first
            assertAll(
                { assertCancelled(failure, process, interrupted, authenticatedPort != null, removalAtFailure) },
                { assertTrue(interrupted, "Startup should retain the interrupt flag") },
                { assertTrue(checkNotNull(process).waitFor(5, TimeUnit.SECONDS), "Owned process should exit") },
                { assertFalse(Files.exists(checkNotNull(directory)), "Owned directory should be removed") },
                { assertNull(engine.activeNode) },
                { assertEquals("untouched", Files.readString(sentinel)) },
                { assertEquals(afterAuth, authenticatedPort != null) },
                {
                    authenticatedPort?.let { port ->
                        assertThrows(ConnectException::class.java) {
                            Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 5_000) }
                        }
                    }
                },
            )
            cleanup.assertionsCompleted = true
        }
        assertTrue(Files.notExists(workspace))
        assertEquals("untouched", Files.readString(sentinel))
    }

    @Test
    fun preservesPrimaryAndBothCleanupFailures(@TempDir workspace: Path) {
        val xray = workspace.resolve("xray.exe")
        val denied = AccessDeniedException(xray.toString())
        val primary = AssertionError("fixture assertion")
        val fallback = IOException("fixture fallback")
        val messages = mutableListOf<String>()
        val cleanup = StagedXhttpCleanup(
            AutoCloseable { throw denied }, xray, workspace,
            childAlive = { false }, fallbackStop = { throw fallback }, report = { messages.add(it) },
        )
        val failure = assertThrows(AssertionError::class.java) { cleanup.use { throw primary } }
        assertSame(primary, failure)
        assertSame(denied, failure.suppressed.single())
        assertSame(fallback, denied.suppressed.single())
        assertEquals(
            listOf("XHTTP_STAGED_CLEANUP_DENIED target=STAGED_EXECUTABLE assertionsCompleted=false childAlive=false"),
            messages,
        )
    }

    @Test
    fun reportsDeniedTargetAndCompletedAssertionsWithoutPath(@TempDir workspace: Path) {
        val xray = workspace.resolve("xray.exe")
        for ((path, target) in listOf(workspace to "WORKSPACE_ROOT", workspace.resolve("other") to "OTHER")) {
            val denied = AccessDeniedException(path.toString())
            val messages = mutableListOf<String>()
            var stopped = false
            val cleanup = StagedXhttpCleanup(
                AutoCloseable { throw denied }, xray, workspace,
                childAlive = { true }, fallbackStop = { stopped = true }, report = { messages.add(it) },
            )
            cleanup.assertionsCompleted = true
            assertSame(denied, assertThrows(AccessDeniedException::class.java) { cleanup.use { } })
            assertTrue(stopped)
            assertEquals(
                listOf("XHTTP_STAGED_CLEANUP_DENIED target=$target assertionsCompleted=true childAlive=true"),
                messages,
            )
        }
    }

    private fun assertCancelled(
        failure: IllegalStateException,
        child: Process?,
        interrupted: Boolean,
        authenticated: Boolean,
        removal: GfVpnRemovalObservation.Outcome,
    ) {
        assertTrue(failure.message.orEmpty().contains("прерван")) {
            val reason = when {
                failure.message == "Не удалось остановить runtime gfVPN" -> "cleanup"
                failure.message?.startsWith("Не удалось подключиться к серверу gfVPN:") == true -> "startup"
                else -> "other"
            }
            "Expected cancellation: reason=$reason, childStarted=${child != null}, childAlive=${child?.isAlive}, " +
                "interrupted=$interrupted, authenticated=$authenticated, firstRemoval=$removal"
        }
    }

    private fun stopProcessIfAlive(process: Process?) {
        if (process != null && process.isAlive) {
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun retriesAnotherAdmittedAddressOfSameProfile(@TempDir temp: Path) {
        val xray = GfVpnRuntimeConfigsTest.binary("ozero.gfvpn.xray", "xray")
        assumeTrue(xray != null, "Xray runtime is not staged")
        val attempts = mutableListOf<String>()
        var probes = 0
        val engine = GfVpnV2Engine(
            binaries = { xray }, workingRoot = temp.resolve("work"),
            ipv4Hosts = mapOf("node.example" to listOf("192.0.2.10", "192.0.2.11")),
            processStarter = { builder ->
                val config = JSONObject(Files.readString(Path.of(builder.command().last())))
                val server = config.getJSONArray("outbounds").getJSONObject(0)
                    .getJSONObject("settings").getJSONArray("vnext").getJSONObject(0)
                assertEquals(id, server.getJSONArray("users").getJSONObject(0).getString("id"))
                attempts += server.getString("address")
                builder.start()
            },
            trafficProbe = { _, _ -> ++probes > 1 },
        )
        val session = engine.startImported(V2RayFmt.parseVLESS(link))
        try {
            assertEquals(listOf("192.0.2.10", "192.0.2.11"), attempts)
            assertEquals(listOf("192.0.2.11"), engine.policyUpstreamHosts(attempts))
        } finally {
            session.close()
        }
        assertFalse(Files.list(temp.resolve("work")).use { it.findAny().isPresent })
    }
}

private class StagedXhttpCleanup(
    private val staged: AutoCloseable,
    private val xray: Path,
    private val workspace: Path,
    private val childAlive: () -> Boolean,
    private val fallbackStop: () -> Unit,
    private val report: (String) -> Unit = { System.err.println(it) },
) : AutoCloseable {
    var assertionsCompleted = false

    override fun close() {
        Thread.interrupted()
        AutoCloseable(fallbackStop).use {
            try {
                staged.close()
            } catch (denied: AccessDeniedException) {
                val target = when (denied.file) {
                    xray.toString() -> "STAGED_EXECUTABLE"
                    workspace.toString() -> "WORKSPACE_ROOT"
                    else -> "OTHER"
                }
                report(
                    "XHTTP_STAGED_CLEANUP_DENIED target=$target " +
                        "assertionsCompleted=$assertionsCompleted childAlive=${childAlive()}",
                )
                throw denied
            }
        }
    }
}
