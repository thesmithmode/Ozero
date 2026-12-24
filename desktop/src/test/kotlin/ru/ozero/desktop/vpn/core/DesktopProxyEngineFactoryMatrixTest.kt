package ru.ozero.desktop.vpn.core

import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.Comparator
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.masque.MasqueProfile
import ru.ozero.desktop.engines.opera.OperaCatalogCleanupTimeoutException
import ru.ozero.desktop.engines.opera.OperaDesktopRegion

class DesktopProxyEngineFactoryMatrixTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `absent host properties fail closed before creating any workspace`() = withLinuxX64 {
        val rig = Rig(temp.resolve("missing"))
        val factory = rig.factory()
        System.clearProperty("os.name")
        assertThrows(UnsupportedOperationException::class.java) { factory.create(DesktopProxyEngineFactory.OPERA_ID) }
        System.clearProperty("os.arch")
        assertThrows(IllegalArgumentException::class.java) { factory.create(DesktopProxyEngineFactory.OPERA_ID) }
        assertFalse(Files.exists(rig.workspace))
    }

    @Test
    fun `packaged adapters retain identity and close without starting a process`() = withLinuxX64 {
        for (id in DesktopProxyEngineFactory.supportedEngineIds()) {
            val rig = Rig(temp.resolve(id))
            rig.resources[expectedResource(id)] = byteArrayOf(1)
            rig.resources["/native/masque/linux-x86_64/ozero-masque-ready"] = byteArrayOf(1)
            val managed = rig.factory(usePackagedAdapter = true).create(id)
            assertEquals(id, managed.id)
            (managed as AutoCloseable).close()
            assertEquals(listOf(rig.workspace), rig.deletedWorkspaces)
            assertFalse(Files.exists(rig.workspace))
        }
    }

    @Test
    fun `workspace cleanup alone can be retried after the delegate retires`() = withLinuxX64 {
        val rig = Rig(temp.resolve("opera"))
        val id = DesktopProxyEngineFactory.OPERA_ID
        rig.resources[expectedResource(id)] = byteArrayOf(1)
        val managed = rig.factory(usePackagedAdapter = true).create(id) as AutoCloseable
        val failure = IOException("workspace in use")
        rig.deleteFailure = failure
        assertSame(failure, assertThrows(IOException::class.java) { managed.close() })
        assertTrue(Files.exists(rig.workspace))
        rig.deleteFailure = null
        managed.close()
        assertFalse(Files.exists(rig.workspace))
    }

    @Test
    fun `failed delegate stop retains its staged workspace for an exact cleanup retry`() = withLinuxX64 {
        val rig = Rig(temp.resolve("opera"))
        rig.resources[expectedResource(DesktopProxyEngineFactory.OPERA_ID)] = byteArrayOf(1)
        val managed = rig.factory().create(DesktopProxyEngineFactory.OPERA_ID) as AutoCloseable
        val failure = IllegalStateException("owned child did not stop")
        rig.delegate.closeFailure = failure
        assertSame(failure, assertThrows(IllegalStateException::class.java) { managed.close() })
        assertTrue(Files.isDirectory(rig.workspace))
        assertTrue(rig.deletedWorkspaces.isEmpty())
        rig.delegate.closeFailure = null
        managed.close()
        managed.close()
        assertFalse(Files.exists(rig.workspace))
        assertEquals(listOf(rig.workspace), rig.deletedWorkspaces)
    }

    @Test
    fun `each engine stages its selected resource and delegates without starting a native runtime`() = withLinuxX64 {
        for (engineId in DesktopProxyEngineFactory.supportedEngineIds().sorted()) {
            val rig = Rig(temp.resolve(engineId))
            val factory = rig.factory()
            val resource = expectedResource(engineId)
            rig.resources[resource] = byteArrayOf(1, 2, 3)
            if (engineId == DesktopProxyEngineFactory.MASQUE_ID) {
                rig.resources["/native/masque/linux-x86_64/ozero-masque-ready"] = byteArrayOf(4, 5)
            }

            val engine = factory.create(engineId)
            assertEquals(engineId, engine.id)
            assertEquals(engineId, rig.createdEngineIds.single())
            assertEquals(resource.substringAfterLast('/'), rig.binaryPaths.single().fileName.toString())
            assertEquals(expectedDataDirectory(engineId), rig.dataDirectories.single().fileName.toString())
            assertEquals(byteArrayOf(1, 2, 3).toList(), Files.readAllBytes(rig.binaryPaths.single()).toList())
            assertEquals(
                setOf(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE,
                ),
                rig.permissionCalls.map { it.second }.first(),
            )
            engine.start("fake config")
            assertEquals("fake config", rig.delegate.lastConfig)
            if (engineId == DesktopProxyEngineFactory.MASQUE_ID) {
                assertTrue(Files.isRegularFile(rig.workspace.resolve("ozero-masque-ready")))
            }
            (engine as AutoCloseable).close()
            assertEquals(1, rig.deletedWorkspaces.size)
            assertFalse(Files.exists(rig.workspace))
        }
    }

    @Test
    fun `missing empty and oversized primary runtimes clean each engine workspace`() = withLinuxX64 {
        for (engineId in DesktopProxyEngineFactory.supportedEngineIds().sorted()) {
            for ((bytes, expectedMessage) in listOf(
                null to "A required desktop proxy runtime is missing from the package.",
                byteArrayOf() to "A required desktop proxy runtime is empty.",
                byteArrayOf(1, 2, 3, 4) to "A desktop proxy runtime exceeds the size limit.",
            )) {
                val rig = Rig(temp.resolve("$engineId-${expectedMessage.hashCode()}"), maxBytes = 3)
                if (bytes != null) rig.resources[expectedResource(engineId)] = bytes
                val failure = assertThrows(IOException::class.java) { rig.factory().create(engineId) }
                assertEquals(expectedMessage, failure.message)
                assertEquals(1, rig.deletedWorkspaces.size)
                assertTrue(rig.createdEngineIds.isEmpty())
                assertFalse(Files.exists(rig.workspace))
            }
        }
    }

    @Test
    fun `masque ready hook extraction errors clean the staged engine workspace`() = withLinuxX64 {
        for ((bytes, expectedMessage) in listOf(
            null to "A required desktop proxy runtime is missing from the package.",
            byteArrayOf() to "A required desktop proxy runtime is empty.",
            byteArrayOf(1, 2, 3, 4) to "A desktop proxy runtime exceeds the size limit.",
        )) {
            val rig = Rig(temp.resolve("hook-${expectedMessage.hashCode()}"), maxBytes = 3)
            rig.resources[expectedResource(DesktopProxyEngineFactory.MASQUE_ID)] = byteArrayOf(7)
            if (bytes != null) rig.resources["/native/masque/linux-x86_64/ozero-masque-ready"] = bytes
            val failure = assertThrows(IOException::class.java) {
                rig.factory().create(DesktopProxyEngineFactory.MASQUE_ID)
            }
            assertEquals(expectedMessage, failure.message)
            assertEquals(1, rig.deletedWorkspaces.size)
            assertTrue(rig.createdEngineIds.isEmpty())
            assertFalse(Files.exists(rig.workspace))
        }
    }

    @Test
    fun `delegate creation failure cleans workspace and preserves cleanup failure as suppressed`() = withLinuxX64 {
        val rig = Rig(temp.resolve("delegate"))
        rig.resources[expectedResource(DesktopProxyEngineFactory.OPERA_ID)] = byteArrayOf(1)
        val delegateFailure = IllegalStateException("adapter construction failed")
        val cleanupFailure = IOException("workspace cleanup failed")
        rig.createAdapterFailure = delegateFailure
        rig.deleteFailure = cleanupFailure

        val actual = assertThrows(IllegalStateException::class.java) {
            rig.factory().create(DesktopProxyEngineFactory.OPERA_ID)
        }

        assertSame(delegateFailure, actual)
        assertEquals(listOf(cleanupFailure), actual.suppressed.toList())
        assertEquals(listOf(DesktopProxyEngineFactory.OPERA_ID), rig.createdEngineIds)
        assertEquals(1, rig.deletedWorkspaces.size)
    }

    @Test
    fun `Opera listing stages and removes its runtime on success and failure`() = withLinuxX64 {
        val success = Rig(temp.resolve("opera-list-success"))
        success.resources[expectedResource(DesktopProxyEngineFactory.OPERA_ID)] = byteArrayOf(1)
        success.operaRows = emptyList()
        val rows = runBlocking { success.factory().listOperaServers(OperaDesktopRegion.EU) }
        assertTrue(rows.isEmpty())
        assertEquals(1, success.deletedWorkspaces.size)

        val failure = Rig(temp.resolve("opera-list-failure"))
        failure.resources[expectedResource(DesktopProxyEngineFactory.OPERA_ID)] = byteArrayOf(1)
        val listingFailure = IOException("catalog failed")
        failure.listingFailure = listingFailure
        val actual = assertThrows(IOException::class.java) {
            runBlocking { failure.factory().listOperaServers(OperaDesktopRegion.AS) }
        }
        assertSame(listingFailure, actual)
        assertEquals(1, failure.deletedWorkspaces.size)
    }

    @Test
    fun `Opera failed retirement keeps exact owner and workspace for retry`() = withLinuxX64 {
        val rig = Rig(temp.resolve("opera-list-active"))
        rig.resources[expectedResource(DesktopProxyEngineFactory.OPERA_ID)] = byteArrayOf(1)
        val timeout = OperaCatalogCleanupTimeoutException(runtimeMayStillBeActive = true)
        var retireAttempts = 0
        rig.listingFailure = DesktopStagedCleanupPending(timeout) {
            if (++retireAttempts == 1) throw IOException("child still active")
        }
        val factory = rig.factory()

        assertSame(
            timeout,
            assertThrows(OperaCatalogCleanupTimeoutException::class.java) {
                runBlocking { factory.listOperaServers(OperaDesktopRegion.EU) }
            }
        )
        assertTrue(rig.deletedWorkspaces.isEmpty())
        assertTrue(Files.exists(rig.workspace))
        assertEquals(1, rig.listingCalls)

        rig.listingFailure = null
        assertThrows(IOException::class.java) { runBlocking { factory.listOperaServers(OperaDesktopRegion.AS) } }
        assertEquals(1, rig.listingCalls)
        assertTrue(Files.exists(rig.workspace))
        assertTrue(factory.stopOperaCatalogAndClose())
        assertEquals(2, retireAttempts)
        assertFalse(Files.exists(rig.workspace))
        assertEquals(1, rig.listingCalls)
    }

    @Test
    fun `region change waits for cancelled native listing retirement`() = withLinuxX64 {
        val rig = Rig(temp.resolve("opera-region-change"))
        rig.resources[expectedResource(DesktopProxyEngineFactory.OPERA_ID)] = byteArrayOf(1)
        val entered = CountDownLatch(1)
        val finishing = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)
        rig.listingAction = {
            if (it == OperaDesktopRegion.EU) {
                entered.countDown()
                try {
                    CountDownLatch(1).await(15, TimeUnit.SECONDS)
                    error("listing did not cancel")
                } catch (failure: InterruptedException) {
                    finishing.countDown()
                    check(allowFinish.await(10, TimeUnit.SECONDS))
                    throw failure
                }
            }
        }
        val factory = rig.factory()
        runBlocking {
            val first = async(Dispatchers.Default) { factory.listOperaServers(OperaDesktopRegion.EU) }
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                first.cancel()
                assertTrue(finishing.await(5, TimeUnit.SECONDS))
                val next = async(start = CoroutineStart.UNDISPATCHED) {
                    factory.listOperaServers(OperaDesktopRegion.AS)
                }
                assertEquals(1, rig.listingCalls)
                assertTrue(Files.exists(rig.workspace))
                allowFinish.countDown()
                first.cancelAndJoin()
                next.await()
                assertEquals(2, rig.listingCalls)
                assertEquals(listOf(rig.workspace, rig.workspace), rig.deletedWorkspaces)
                assertFalse(Files.exists(rig.workspace))
            } finally {
                allowFinish.countDown()
                first.cancelAndJoin()
            }
        }
    }

    @Test
    fun `Opera catalog shutdown interrupts exact active listing and waits for retirement`() = withLinuxX64 {
        val rig = Rig(temp.resolve("opera-list-shutdown"))
        rig.resources[expectedResource(DesktopProxyEngineFactory.OPERA_ID)] = byteArrayOf(1)
        val entered = CountDownLatch(1)
        val finished = CountDownLatch(1)
        rig.listingAction = {
            entered.countDown()
            CountDownLatch(1).await(15, TimeUnit.SECONDS)
            error("listing did not cancel")
        }
        val factory = rig.factory()
        val worker = Thread {
            try {
                runCatching { runBlocking { factory.listOperaServers(OperaDesktopRegion.EU) } }
            } finally {
                finished.countDown()
            }
        }.apply { isDaemon = true }
        worker.start()
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        assertTrue(factory.stopOperaCatalogAndClose())
        assertTrue(finished.await(5, TimeUnit.SECONDS))
        assertEquals(1, rig.listingCalls)
        assertFalse(Files.exists(rig.workspace))
        assertThrows(IllegalStateException::class.java) {
            runBlocking { factory.listOperaServers(OperaDesktopRegion.AS) }
        }
    }

    @Test
    fun `Masque registration validates terms before staging and always cleans its workspace`() = withLinuxX64 {
        val rejected = Rig(temp.resolve("registration-rejected"))
        assertThrows(IllegalArgumentException::class.java) { rejected.factory().registerMasque(false) }
        assertFalse(Files.exists(rejected.workspace))

        val accepted = Rig(temp.resolve("registration-accepted"))
        accepted.resources[expectedResource(DesktopProxyEngineFactory.MASQUE_ID)] = byteArrayOf(1)
        accepted.resources["/native/masque/linux-x86_64/ozero-masque-ready"] = byteArrayOf(2)
        val profile = accepted.factory().registerMasque(true)
        assertTrue(profile.exportJson().contains("private_key"))
        assertEquals(1, accepted.deletedWorkspaces.size)
        assertFalse(Files.exists(accepted.workspace))
    }

    @Test
    fun `failed Masque registration cleans its staged workspace`() = withLinuxX64 {
        val rig = Rig(temp.resolve("registration-failed"))
        rig.resources[expectedResource(DesktopProxyEngineFactory.MASQUE_ID)] = byteArrayOf(1)
        val failure = IllegalStateException("registration failed")
        rig.registrationFailure = failure

        val actual = assertThrows(IllegalStateException::class.java) { rig.factory().registerMasque(true) }

        assertSame(failure, actual)
        assertEquals(listOf(rig.workspace), rig.deletedWorkspaces)
        assertFalse(Files.exists(rig.workspace))
    }

    @Test
    fun `Masque failed native retirement blocks a second registration and preserves workspace`() = withLinuxX64 {
        val rig = Rig(temp.resolve("registration-active-cleanup"))
        rig.resources[expectedResource(DesktopProxyEngineFactory.MASQUE_ID)] = byteArrayOf(1)
        val original = IllegalStateException("original registration failure")
        var retireAttempts = 0
        rig.registrationFailure = DesktopStagedCleanupPending(original) {
            if (++retireAttempts == 1) throw IOException("child still active")
        }
        val factory = rig.factory()
        assertSame(original, assertThrows(IllegalStateException::class.java) { factory.registerMasque(true) })
        assertEquals(1, rig.registrationCalls)
        assertTrue(Files.exists(rig.workspace))
        assertTrue(rig.deletedWorkspaces.isEmpty())

        rig.registrationFailure = null
        assertThrows(IOException::class.java) { factory.registerMasque(true) }
        assertEquals(1, rig.registrationCalls)
        assertTrue(Files.exists(rig.workspace))
        assertTrue(rig.deletedWorkspaces.isEmpty())

        factory.registerMasque(true)
        assertEquals(2, retireAttempts)
        assertEquals(2, rig.registrationCalls)
        assertEquals(listOf(rig.workspace, rig.workspace), rig.deletedWorkspaces)
        assertFalse(Files.exists(rig.workspace))
    }

    @Test
    fun `Masque registration shutdown interrupts exact active flight and waits for cleanup`() = withLinuxX64 {
        val rig = Rig(temp.resolve("registration-shutdown"))
        rig.resources[expectedResource(DesktopProxyEngineFactory.MASQUE_ID)] = byteArrayOf(1)
        val entered = CountDownLatch(1)
        val completed = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        rig.registrationAction = {
            entered.countDown()
            CountDownLatch(1).await(15, TimeUnit.SECONDS)
            error("registration did not cancel")
        }
        val factory = rig.factory()
        val worker = Thread {
            try {
                factory.registerMasque(true)
            } catch (caught: Throwable) {
                failure.set(caught)
            } finally {
                completed.countDown()
            }
        }.apply { isDaemon = true }
        worker.start()
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        assertTrue(factory.stopMasqueRegistrationAndClose())
        assertTrue(completed.await(5, TimeUnit.SECONDS))
        assertTrue(failure.get() is InterruptedException)
        assertEquals(1, rig.registrationCalls)
        assertEquals(listOf(rig.workspace), rig.deletedWorkspaces)
        assertFalse(Files.exists(rig.workspace))
        assertThrows(IllegalStateException::class.java) { factory.registerMasque(true) }
    }

    @Test
    fun `Masque workspace-only cleanup is retried without starting another registration`() = withLinuxX64 {
        val rig = Rig(temp.resolve("registration-workspace-retry"))
        rig.resources[expectedResource(DesktopProxyEngineFactory.MASQUE_ID)] = byteArrayOf(1)
        val original = IllegalStateException("registration failed")
        rig.registrationFailure = original
        rig.deleteFailure = IOException("workspace busy")
        val factory = rig.factory()
        assertSame(original, assertThrows(IllegalStateException::class.java) { factory.registerMasque(true) })
        assertTrue(original.suppressed.any { it.message == "workspace busy" })
        assertThrows(IOException::class.java) { factory.registerMasque(true) }
        assertEquals(1, rig.registrationCalls)
        rig.deleteFailure = null
        assertTrue(factory.stopMasqueRegistrationAndClose())
        assertFalse(Files.exists(rig.workspace))
        assertEquals(1, rig.registrationCalls)
    }

    private fun withLinuxX64(block: () -> Unit) = synchronized(System.getProperties()) {
        val properties = System.getProperties()
        val originalOs = properties.getProperty("os.name")
        val originalArch = properties.getProperty("os.arch")
        try {
            properties.setProperty("os.name", "Linux")
            properties.setProperty("os.arch", "amd64")
            block()
        } finally {
            if (originalOs == null) properties.remove("os.name") else properties.setProperty("os.name", originalOs)
            if (originalArch == null) properties.remove("os.arch") else properties.setProperty("os.arch", originalArch)
        }
    }

    private class Rig(val workspace: Path, private val maxBytes: Long = 256) {
        val resources = mutableMapOf<String, ByteArray>()
        val deletedWorkspaces = mutableListOf<Path>()
        val permissionCalls = mutableListOf<Pair<Path, Set<PosixFilePermission>>>()
        val createdEngineIds = mutableListOf<String>()
        val binaryPaths = mutableListOf<Path>()
        val dataDirectories = mutableListOf<Path>()
        val delegate = FakeDelegate("test-engine")
        var createAdapterFailure: Throwable? = null
        var deleteFailure: Throwable? = null
        var listingFailure: Throwable? = null
        var listingCalls = 0
        var listingAction: ((OperaDesktopRegion) -> Unit)? = null
        var registrationFailure: Throwable? = null
        var registrationCalls = 0
        var registrationAction: (() -> Unit)? = null
        var operaRows = emptyList<ru.ozero.desktop.engines.opera.OperaDesktopServer>()

        fun factory(usePackagedAdapter: Boolean = false) = DesktopProxyEngineFactoryImplementation(
            resourceOpener = { resource -> resources[resource]?.let(::ByteArrayInputStream) },
            createWorkspace = {
                Files.createDirectories(workspace.parent)
                Files.createTempDirectory(workspace.parent, "factory-").let { created ->
                    // Pin the workspace path so the test can assert cleanup deterministically.
                    if (created != workspace) {
                        Files.move(created, workspace)
                    }
                    workspace
                }
            },
            setPermissions = { path, permissions -> permissionCalls += path to permissions },
            deleteTree = { path ->
                deletedWorkspaces.add(path)
                deleteFailure?.let { throw it }
                if (Files.exists(path)) {
                    Files.walk(path).use { paths ->
                        paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
                    }
                }
            },
            createAdapter = { engineId, binary, dataDirectory ->
                createdEngineIds += engineId
                binaryPaths.add(binary)
                dataDirectories.add(dataDirectory)
                createAdapterFailure?.let { throw it }
                if (usePackagedAdapter) {
                    DesktopProxyEngineFactory.createAdapter(engineId, binary, dataDirectory)
                } else {
                    delegate.apply { id = engineId }
                }
            },
            registerMasque = { _, _, accepted ->
                assertTrue(accepted)
                registrationCalls++
                registrationAction?.invoke()
                registrationFailure?.let { throw it }
                MasqueProfile.parse(
                    """
                    {"private_key":"key","endpoint_pub_key":"pub","endpoint_v4":"192.0.2.1",
                     "ipv4":"192.0.2.2","ipv6":"2001:db8::1","id":"id","access_token":"token"}
                    """.trimIndent(),
                )
            },
            listOperaServers = { _, _, region ->
                listingCalls++
                listingAction?.invoke(region)
                listingFailure?.let { throw it }
                operaRows
            },
            maxRuntimeBytes = maxBytes,
        )
    }

    private class FakeDelegate(override var id: String) : DesktopLoopbackOnlyProxyEngine, AutoCloseable {
        var lastConfig: String? = null
        var closeFailure: Throwable? = null

        override fun start(configJson: String): ProxyEngineSession {
            lastConfig = configJson
            return ProxyEngineSession("127.0.0.1", 1080) {}
        }

        override fun close() {
            closeFailure?.let { throw it }
        }
    }
}

private fun expectedResource(engineId: String): String = when (engineId) {
    DesktopProxyEngineFactory.MASQUE_ID -> "/native/masque/linux-x86_64/usque"
    DesktopProxyEngineFactory.OPERA_ID -> "/native/opera/linux-x86_64/opera-proxy"
    else -> error("unexpected test engine: $engineId")
}

private fun expectedDataDirectory(engineId: String): String = when (engineId) {
    DesktopProxyEngineFactory.MASQUE_ID -> "masque-data"
    DesktopProxyEngineFactory.OPERA_ID -> "opera-data"
    else -> error("unexpected test engine: $engineId")
}
