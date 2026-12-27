package ru.ozero.singboxconfig

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.singboxfmt.LocalProxyBean
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PsiphonSessionTest {
    @TempDir
    lateinit var root: File

    private val entry = """192.0.2.1    {"ipAddress":"192.0.2.1"}""".toByteArray()
        .joinToString("") { "%02x".format(it) }
    private fun bean() = LocalProxyBean().apply {
        protocol = "psiphon"
        propagationChannelId = "test"
        sponsorId = "owner"
        targetServerEntry = entry
    }

    private fun workspace(): PsiphonWorkspace {
        val folder = root.resolve("private").apply { check(mkdir()) }
        return PsiphonWorkspace(folder, folder.resolve("bundled"))
    }

    private fun session(
        process: Child,
        timeout: Long = 1_000,
        verify: suspend (Int) -> Boolean = { true },
    ) = PsiphonSession(
        stage = ::workspace,
        verify = verify,
        launch = { workspace ->
            assertEquals(root.resolve("private/bundled"), workspace.executable)
            process
        },
        startupTimeoutMs = timeout,
    )

    @Test
    fun removesInheritedProxyVariablesFromTheChildEnvironment() {
        val environment = mutableMapOf(
            "HTTP_PROXY" to "secret",
            "https_proxy" to "secret",
            "NO_PROXY" to "secret",
            "PATH" to "keep",
        )
        clearPsiphonProxyEnvironment(environment)
        assertEquals(mapOf("PATH" to "keep"), environment)
    }

    @Test
    fun onlyReportsOwnedSessionAndProbesTheFinalProxy() = runBlocking {
        val process = Child()
        val probes = mutableListOf<Int>()
        val engine = session(process) {
            probes += it
            it == 1080
        }
        assertFalse(engine.isReady())
        assertFalse(engine.verifyRoute(1080))
        assertEquals(12345, engine.start(bean()))
        assertEquals(12345, engine.port)
        assertTrue(engine.isReady())
        assertTrue(process.received.toString("UTF-8").contains(entry))
        assertFalse(root.resolve("private").listFiles().orEmpty().isNotEmpty())
        assertFailsWith<IllegalStateException> { engine.start(bean()) }
        assertTrue(engine.verifyRoute(1080))
        assertFalse(engine.verifyRoute(1081))
        assertFalse(engine.verifyRoute(0))
        assertFalse(engine.verifyRoute(65536))
        assertEquals(listOf(1080, 1081), probes)
        process.running = false
        assertFalse(engine.isReady())
        assertFalse(engine.verifyRoute(1080))
        engine.stop()
        engine.stop()
        assertTrue(root.listFiles().orEmpty().isEmpty())
        assertEquals(0, engine.port)
    }

    @Test
    fun rejectsForeignOrUnsafeProfilesBeforeStaging() = runBlocking {
        val child = Child()
        val engine = session(child)
        assertFailsWith<IllegalArgumentException> { engine.start(bean().apply { protocol = "tor" }) }
        assertFailsWith<IllegalArgumentException> { engine.start(bean().apply { targetServerEntry = "" }) }
        assertFailsWith<IllegalArgumentException> { engine.start(bean().apply { egressRegion = "usa" }) }
        assertFailsWith<IllegalArgumentException> { engine.start(bean().apply { sponsorId = "a\nb" }) }
        assertFailsWith<IllegalArgumentException> {
            engine.start(bean().apply { propagationChannelId = "a".repeat(65537) })
        }
        assertTrue(root.listFiles().orEmpty().isEmpty())
        assertEquals(0, child.received.size())
    }

    @Test
    fun encodedEntryUsesTheSameBoundariesAtStartup() = runBlocking {
        for (entry in listOf("aB".repeat(16), "0f".repeat(32768))) {
            val child = Child()
            val engine = session(child)
            assertEquals(12345, engine.start(bean().apply { targetServerEntry = entry }))
            engine.stop()
        }
        for (entry in listOf("", "ab".repeat(15), "a".repeat(33), "ab".repeat(32769), "g" + "0".repeat(31), "entry")) {
            val child = Child()
            assertFailsWith<IllegalArgumentException> {
                session(child).start(bean().apply { targetServerEntry = entry })
            }
            assertEquals(0, child.received.size())
            assertTrue(root.listFiles().orEmpty().isEmpty())
        }
    }

    @Test
    fun failedStartsCloseOnlyOwnedProcessAndRemovePrivateFiles() = runBlocking {
        root.resolve("other").writeText("preserve")
        for (line in listOf("PSIPHON 0\n", "PSIPHON 65536\n", "1234\n", "private-error\n", "x".repeat(90), "")) {
            val child = Child(line)
            val engine = session(child, timeout = 100)
            val failure = assertFailsWith<IllegalStateException> { engine.start(bean()) }
            assertFalse(failure.toString().contains("private-error"))
            assertFalse(failure.toString().contains(entry))
            assertFalse(child.running)
            assertFalse(engine.isReady())
            assertEquals(listOf("other"), root.list().orEmpty().toList())
        }
    }

    @Test
    fun executableFailureAndExitBeforeReadyDoNotLeakWorkspaces() = runBlocking {
        val unavailable = PsiphonSession(::workspace, { true }, launch = { throw IOException() })
        assertFailsWith<IOException> { unavailable.start(bean()) }
        val exited = Child().apply { running = false }
        assertFailsWith<IllegalStateException> { session(exited).start(bean()) }
        assertTrue(root.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun cancellationReapsStartingChildAndAllowsNextConnection() = runBlocking {
        val child = Child("")
        val engine = session(child, timeout = 30_000)
        val start = launch { engine.start(bean()) }
        withTimeout(3_000) { child.written.await() }
        start.cancelAndJoin()
        assertFalse(child.running)
        assertFalse(engine.isReady())
        assertTrue(root.listFiles().orEmpty().isEmpty())
        val next = Child()
        val replacement = session(next)
        replacement.start(bean())
        replacement.stop()
        assertFalse(next.running)
    }

    @Test
    fun explicitStopCancelsStartupAndLeavesTheSessionStopped() = runBlocking {
        val child = Child("")
        val engine = session(child, timeout = 30_000)
        val starting = launch { runCatching { engine.start(bean()) } }
        withTimeout(3_000) { child.written.await() }
        engine.stop()
        starting.join()
        assertFalse(engine.isReady())
        assertFalse(child.running)
        assertTrue(root.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun stopDuringLaunchWaitsForAndReapsTheLateChild() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val child = Child()
        val engine = PsiphonSession(::workspace, { true }, launch = {
            entered.countDown()
            check(release.await(3, TimeUnit.SECONDS))
            child
        })
        val starting = launch(Dispatchers.IO) { runCatching { engine.start(bean()) } }
        check(entered.await(3, TimeUnit.SECONDS))
        val stopping = launch(Dispatchers.IO) { engine.stop() }
        release.countDown()
        withTimeout(3_000) {
            starting.join()
            stopping.join()
        }
        assertFalse(child.running)
        assertFalse(engine.isReady())
        assertTrue(root.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun concurrentStopsWaitForTheSameChild() = runBlocking {
        val child = Child().apply { blockDestroy = CountDownLatch(1) }
        val engine = session(child)
        engine.start(bean())
        val first = launch(Dispatchers.IO) { engine.stop() }
        check(child.destroyEntered.await(3, TimeUnit.SECONDS))
        val second = launch(Dispatchers.IO) { engine.stop() }
        kotlinx.coroutines.delay(50)
        assertFalse(second.isCompleted)
        assertFailsWith<IllegalStateException> { engine.start(bean()) }
        child.blockDestroy?.countDown()
        withTimeout(3_000) {
            first.join()
            second.join()
        }
        assertFalse(child.running)
    }

    @Test
    fun retainsOwnershipWhenAChildRefusesToStop() = runBlocking {
        val child = Child().apply { refuseStop = true }
        val engine = session(child)
        engine.start(bean())
        assertFailsWith<IllegalStateException> { engine.stop() }
        assertFalse(engine.isReady())
        assertFailsWith<IllegalStateException> { engine.start(bean()) }
        assertTrue(root.resolve("private").exists())
        child.refuseStop = false
        engine.stop()
        assertFalse(child.running)
        assertFalse(root.resolve("private").exists())
    }

    @Test
    fun forcedTerminationReapsChildAndRemovesWorkspace() = runBlocking {
        val child = Child().apply { refuseStop = true }
        var forced = 0
        val engine = PsiphonSession(::workspace, { true }, launch = { child }, forceStop = {
            forced++
            child.running = false
        })
        engine.start(bean())
        engine.stop()
        assertEquals(1, forced)
        assertFalse(child.running)
        assertFalse(engine.isReady())
        assertFalse(root.resolve("private").exists())
    }

    @Test
    fun cannotVerifyRouteIfTheTunnelDiesDuringProbe() = runBlocking {
        val child = Child()
        val engine = session(child) {
            child.running = false
            true
        }
        engine.start(bean())
        assertFalse(engine.verifyRoute(1080))
        engine.stop()
    }

    private class Child(message: String = "PSIPHON 12345\n") : Process() {
        val written = CompletableDeferred<Unit>()
        val received = object : ByteArrayOutputStream() {
            override fun flush() {
                written.complete(Unit)
            }
        }
        private val notices = ByteArrayInputStream(message.toByteArray())

        @Volatile
        var running = true
        var refuseStop = false
        var blockDestroy: CountDownLatch? = null
        val destroyEntered = CountDownLatch(1)

        override fun getOutputStream() = received
        override fun getInputStream() = notices
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun waitFor() = exitValue()
        override fun exitValue(): Int = if (running) throw IllegalThreadStateException() else 0
        override fun destroy() {
            destroyEntered.countDown()
            check(blockDestroy?.await(3, TimeUnit.SECONDS) != false)
            if (!refuseStop) running = false
        }
        override fun destroyForcibly(): Process {
            destroy()
            return this
        }
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = !running
    }
}
