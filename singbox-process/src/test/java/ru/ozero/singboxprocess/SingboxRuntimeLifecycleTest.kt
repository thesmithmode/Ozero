package ru.ozero.singboxprocess

import android.content.Context
import android.net.ConnectivityManager
import io.mockk.every
import io.mockk.mockk
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.Libbox
import java.io.File
import org.junit.jupiter.api.io.TempDir
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SingboxRuntimeLifecycleTest {
    private val context = mockk<Context>()
    private val protector = SingboxProtectorBridge(mockk())
    private val closed = mutableListOf<Int>()
    private val descriptor = DetachedTunFd(41, closed::add)
    private val startup = listOf("create", "start", "check:{}", "load:{}")

    @BeforeEach
    fun prepare() {
        val connectivity = mockk<ConnectivityManager>()
        every { context.applicationContext } returns context
        every { context.getSystemService(ConnectivityManager::class.java) } returns connectivity
        Dispatchers.setMain(Dispatchers.Unconfined)
    }

    @AfterEach
    fun cleanup() {
        try {
            CommandServer.failures.clear()
            runBlocking { SingboxRuntime.stop() }
        } finally {
            CommandServer.calls.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `a live server requires both callback references and keeps ownership while they are restored`() = runBlocking {
        startTun()
        val runtime = SingboxRuntime::class.java
        val callbacks = listOf("platformInterface", "commandServerHandler").map { name ->
            runtime.getDeclaredField(name).apply { isAccessible = true }
        }
        val original = callbacks.map { it.get(null) }
        try {
            for ((platform, handler) in listOf(false to true, true to false, false to false, true to true)) {
                callbacks[0].set(null, original[0].takeIf { platform })
                callbacks[1].set(null, original[1].takeIf { handler })
                assertEquals(platform && handler, SingboxRuntime.isRunning())
                assertFalse(SingboxRuntime.startIfIdle(context, 99, "probe", protector))
                assertEquals(startup, CommandServer.calls)
                assertTrue(closed.isEmpty())
            }
        } finally {
            callbacks.forEachIndexed { index, field -> field.set(null, original[index]) }
        }
        SingboxRuntime.stop(1)
        assertEquals(listOf(41), closed)
        assertFalse(SingboxRuntime.isRunning())
    }

    @Test
    fun `restart releases an existing server even when role and owner metadata are missing`() = runBlocking {
        startTun()
        for (field in listOf("activeRuntimeRole", "activeOwnerId")) {
            SingboxRuntime::class.java.getDeclaredField(field).apply { isAccessible = true }.set(null, null)
        }
        SingboxRuntime.start(context, 7, -1, "{}", protector)
        assertEquals(startup + listOf("closeService", "close") + startup, CommandServer.calls)
        assertEquals(listOf(41), closed)
        SingboxRuntime.stop(1)
        assertTrue(SingboxRuntime.isRunning())
        SingboxRuntime.stop(7)
        assertFalse(SingboxRuntime.isRunning())
        assertEquals(2, CommandServer.calls.count { it == "close" })
        assertEquals(listOf(41), closed)
    }

    @Test
    fun `probe cannot replace the active owner and stale stops preserve its descriptor`() = runBlocking {
        startTun()
        assertTrue(SingboxRuntime.isRunning())
        assertFalse(SingboxRuntime.startIfIdle(context, 2, "probe", protector))
        SingboxRuntime.stop(2)
        assertTrue(closed.isEmpty())
        assertEquals(startup, CommandServer.calls)

        SingboxRuntime.stop(1)
        SingboxRuntime.stop(1)

        assertEquals(listOf(41), closed)
        assertEquals(startup + listOf("closeService", "close"), CommandServer.calls)
        assertFalse(SingboxRuntime.isRunning())
        assertTrue(SingboxRuntime.startIfIdle(context, 2, "probe", protector))
        assertTrue(SingboxRuntime.isRunning())
        SingboxRuntime.stop(2)
        assertFalse(SingboxRuntime.isRunning())
    }

    @Test
    fun `proxy restart closes the old server before accepting the next owner`() = runBlocking {
        startTun()
        SingboxRuntime.start(context, 2, -1, "{}", protector)
        SingboxRuntime.stop(1)

        assertEquals(startup + listOf("closeService", "close") + startup, CommandServer.calls)
        assertEquals(listOf(41), closed)
        assertTrue(SingboxRuntime.isRunning())
        SingboxRuntime.stop(2)
        assertFalse(SingboxRuntime.isRunning())
    }

    @Test
    fun `mismatched descriptor fails before command server allocation`() = runBlocking {
        assertFailsWith<IllegalStateException> {
            SingboxRuntime.start(context, 1, 42, "{}", protector, descriptor)
        }
        assertTrue(CommandServer.calls.isEmpty())
        assertEquals(TunFdOwnershipState.DETACHED, descriptor.state)
        assertTrue(descriptor.closeIfDetached())
    }

    @Test
    fun `startup failures release only acquired resources and allow a fresh attempt`() = runBlocking {
        startup.forEachIndexed { index, step ->
            val failure = IllegalArgumentException(step)
            CommandServer.failures[step] = failure
            val fd = DetachedTunFd(50 + index, closed::add)

            val thrown = assertFailsWith<IllegalArgumentException> {
                SingboxRuntime.start(context, 1, fd.fd, "{}", protector, fd)
            }

            val cleanup = when (step) {
                "create" -> emptyList()
                "load:{}" -> listOf("closeService", "close")
                else -> listOf("close")
            }
            assertSame(failure, thrown)
            assertEquals(startup.take(index + 1) + cleanup, CommandServer.calls)
            assertFalse(SingboxRuntime.isRunning())
            assertFalse(fd.closeIfDetached())
            assertEquals((50..50 + index).toList(), closed)
            CommandServer.calls.clear()
        }
        startTun()
        assertTrue(SingboxRuntime.isRunning())
    }

    @Test
    fun `failed startup cleanup keeps owner and suppresses teardown error until retry`() = runBlocking {
        val load = IllegalArgumentException("load")
        val teardown = IllegalStateException("service")
        CommandServer.failures["load:{}"] = load
        CommandServer.failures["closeService"] = teardown

        val thrown = assertFailsWith<IllegalArgumentException> { startTun() }

        assertSame(load, thrown)
        assertSame(teardown, thrown.suppressed.single())
        assertEquals(startup + "closeService", CommandServer.calls)
        assertTrue(SingboxRuntime.isRunning())
        SingboxRuntime.stop(2)
        assertTrue(closed.isEmpty())
        SingboxRuntime.stop(1)
        assertEquals(listOf(41), closed)
        assertFalse(SingboxRuntime.isRunning())
    }

    @Test
    fun `failed restart and stop retain the original server until close succeeds`() = runBlocking {
        startTun()
        val failure = IllegalStateException("busy")
        CommandServer.failures["closeService"] = failure

        val restart = assertFailsWith<IllegalStateException> {
            SingboxRuntime.start(context, 2, -1, "replacement", protector)
        }

        assertSame(failure, restart.cause)
        assertEquals(startup + "closeService", CommandServer.calls)
        CommandServer.failures["close"] = failure
        val stop = assertFailsWith<IllegalStateException> { SingboxRuntime.stop(1) }
        assertSame(failure, stop.cause)
        assertTrue(SingboxRuntime.isRunning())
        assertTrue(closed.isEmpty())
        SingboxRuntime.stop(1)
        assertEquals(listOf(41), closed)
        assertFalse(SingboxRuntime.isRunning())
    }

    private suspend fun startTun() {
        SingboxRuntime.start(context, 1, descriptor.fd, "{}", protector, descriptor)
    }

    @Test
    fun `setup keeps the first root and startup replaces a stale socket before recording ownership`(
        @TempDir root: File,
    ) = runBlocking {
        val runtime = SingboxRuntime::class.java
        val base = runtime.getDeclaredField("basePath").apply { isAccessible = true }
        val done = runtime.getDeclaredField("setupDone").apply { isAccessible = true }
        val previousPath = base.get(null)
        val initialized = done.getBoolean(null)
        try {
            SingboxRuntime.setup(root.absolutePath)
            SingboxRuntime.setup(File(root, "other").absolutePath)
            val options = Libbox.setups.single()
            assertEquals(root.absolutePath, options.basePath)
            assertEquals(root.absolutePath, options.workingPath)
            assertEquals(File(root, "tmp").absolutePath, options.tempPath)
            val socket = File(root, "command.sock")
            socket.writeText("stale")
            startTun()
            assertFalse(socket.exists())
            SingboxRuntime.stop(1)
            val checkpoints = File(root, "runtime-checkpoints.log").readLines()
            assertTrue(checkpoints.any { "runtime-started role=VPN_TUN owner=1 fd=41" in it })
            assertTrue(checkpoints.last().contains("runtime-stopped role=VPN_TUN owner=1"))
            assertEquals(listOf(41), closed)
        } finally {
            Libbox.setups.clear()
            base.set(null, previousPath)
            done.setBoolean(null, initialized)
        }
    }

    @Test
    fun `route observation is enabled for active runtime and removed on stop but excluded from probes`() = runBlocking {
        val config = """{"outbounds":[{"type":"direct","tag":"direct"}]}"""
        val observation = SingboxRuntime::class.java.getDeclaredField("routeObservation").apply { isAccessible = true }

        SingboxRuntime.start(context, 1, -1, config, protector)
        val validated = CommandServer.calls.single { it.startsWith("check:") }.removePrefix("check:")
        assertNotNull(JSONObject(validated).getJSONObject("experimental").getJSONObject("clash_api"))
        assertTrue(CommandServer.calls.contains("load:$validated"))
        assertNotNull(observation.get(null))
        SingboxRuntime.stop(1)
        assertNull(observation.get(null))

        CommandServer.calls.clear()
        assertTrue(SingboxRuntime.startIfIdle(context, 2, config, protector))
        assertTrue(CommandServer.calls.contains("check:$config"))
        assertTrue(CommandServer.calls.contains("load:$config"))
        assertNull(observation.get(null))
        SingboxRuntime.stop(2)
    }
}
