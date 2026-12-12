package ru.ozero.singboxprocess

import android.content.Context
import android.net.ConnectivityManager
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.TunOptions
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.enginesingbox.ISingboxEngineProcess
import ru.ozero.enginesingbox.ISingboxProtector
import ru.ozero.enginesingbox.SingboxStats
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SingboxEngineServiceSessionTest {
    @TempDir
    lateinit var temp: File
    private val context = mockk<Context>()
    private val protector = mockk<ISingboxProtector>()
    private val release = CountDownLatch(1)
    private val service = object : SingboxEngineService() {
        override fun getApplicationContext(): Context = context
    }
    private val api get() = service.onBind(null) as ISingboxEngineProcess

    @BeforeEach
    fun setup() {
        val connectivity = mockk<ConnectivityManager>()
        every { context.getSystemService(ConnectivityManager::class.java) } returns connectivity
        Dispatchers.setMain(Dispatchers.Unconfined)
        mockkStatic(SystemClock::class, Process::class, ParcelFileDescriptor::class)
        every { SystemClock.sleep(any()) } answers {
            release.await(20, TimeUnit.SECONDS)
            Unit
        }
        every { Process.myPid() } returns 271
        every { Process.killProcess(any()) } returns Unit
    }

    @AfterEach
    fun cleanup() {
        try {
            CommandServer.onLoad = null
            CommandServer.onCloseService = null
            CommandServer.failures.clear()
            runBlocking { SingboxRuntime.stop() }
        } finally {
            CommandServer.calls.clear()
            release.countDown()
            Dispatchers.resetMain()
            unmockkStatic(SystemClock::class, Process::class, ParcelFileDescriptor::class)
        }
    }

    @Test
    fun `a native start returning after the watchdog cannot report success`() {
        val expired = CountDownLatch(1)
        val terminate = CountDownLatch(1)
        every { SystemClock.sleep(15_000L) } answers {
            expired.await(5, TimeUnit.SECONDS)
            Unit
        }
        every { Process.killProcess(271) } answers { terminate.countDown() }
        CommandServer.onLoad = {
            expired.countDown()
            check(terminate.await(5, TimeUnit.SECONDS))
        }
        val failure = assertFailsWith<IllegalStateException> { api.startProxyMode(62, "late", protector) }
        assertEquals("native start watchdog expired", failure.message)
        assertFalse(api.runtimeRunning())
        assertEquals(1, CommandServer.calls.count { it == "closeService" })
        verify(exactly = 1) { Process.killProcess(271) }
    }

    @Test
    fun `watchdog and a delayed stop failure request termination only once`() {
        val expired = CountDownLatch(1)
        val terminate = CountDownLatch(1)
        every { SystemClock.sleep(4_000L) } answers {
            expired.await(5, TimeUnit.SECONDS)
            Unit
        }
        every { Process.killProcess(271) } answers { terminate.countDown() }
        api.startProxyMode(63, "active", protector)
        CommandServer.onCloseService = {
            expired.countDown()
            check(terminate.await(5, TimeUnit.SECONDS))
            throw IllegalStateException()
        }
        assertFalse(api.stopAndWait(63, 4_000))
        assertTrue(api.runtimeRunning())
        CommandServer.onCloseService = null
        assertTrue(api.stopAndWait(63, 3_000))
        assertFalse(api.runtimeRunning())
        verify(exactly = 1) { Process.killProcess(271) }
    }

    @Test
    fun `native failures without messages roll back both configuration stages and permit retry`() {
        for (stage in listOf("check", "load")) {
            val failure = IllegalArgumentException()
            CommandServer.failures["$stage:broken"] = failure
            val thrown = assertFailsWith<IllegalArgumentException> { api.startProxyMode(65, "broken", protector) }
            assertSame(failure, thrown)
            assertFalse(api.runtimeRunning())
        }
        api.startProxyMode(66, "fresh", protector)
        assertTrue(api.runtimeRunning())
        assertTrue(api.stopAndWait(66, 3_000))
        verify(exactly = 0) { Process.killProcess(any()) }
    }

    @Test
    fun `service binds a stable endpoint and probe admission respects the current owner`() {
        assertSame(api.asBinder(), service.onBind(null))
        assertEquals(271, api.processId())
        assertEquals(SingboxStats(), api.stats)
        assertFalse(api.runtimeRunning())

        api.startProxyMode(1, "full", protector)
        assertTrue(api.runtimeRunning())
        assertFalse(api.startProxyModeIfIdle(2, "probe", protector))
        assertTrue(api.stopAndWait(2, 3000))
        assertTrue(api.runtimeRunning())
        api.stop(1)
        assertFalse(api.runtimeRunning())
        assertTrue(api.startProxyModeIfIdle(2, "probe", protector))

        service.onDestroy()

        assertFalse(api.runtimeRunning())
        assertEquals(listOf("load:full", "load:probe"), CommandServer.calls.filter { it.startsWith("load:") })
        assertEquals(2, CommandServer.calls.count { it == "closeService" })
        verify(exactly = 0) { Process.killProcess(any()) }
    }

    @Test
    fun `both proxy entry points recover after native configuration rejection`() {
        for (probe in listOf(false, true)) {
            val rejection = IllegalArgumentException("rejected")
            CommandServer.failures["check:bad"] = rejection
            val thrown = assertFailsWith<IllegalArgumentException> {
                if (probe) api.startProxyModeIfIdle(8, "bad", protector) else api.startProxyMode(8, "bad", protector)
            }
            assertSame(rejection, thrown)
            assertFalse(api.runtimeRunning())
            assertTrue(api.startProxyModeIfIdle(9, "ok", protector))
            api.stop(9)
        }
        assertEquals(2, CommandServer.calls.count { it == "load:ok" })
        assertFalse("load:bad" in CommandServer.calls)
        verify(exactly = 0) { Process.killProcess(any()) }
    }

    @Test
    fun `TUN ownership is transferred once for inline and file configurations`() {
        val options = mockk<TunOptions>(relaxed = true)
        val file = File(temp, "config.json").apply { writeText("from-file") }
        for (fromFile in listOf(false, true)) {
            val fd = if (fromFile) 83 else 82
            val input = mockk<ParcelFileDescriptor>()
            val owner = mockk<ParcelFileDescriptor>(relaxed = true)
            every { input.detachFd() } returns fd
            every { ParcelFileDescriptor.adoptFd(fd) } returns owner
            CommandServer.onLoad = { platform -> assertEquals(fd, platform.openTun(options)) }

            if (fromFile) {
                api.startWithConfigFile(3, input, file.path, protector)
            } else {
                api.startWithConfig(3, input, "inline", protector)
            }

            assertTrue(api.runtimeRunning())
            verify(exactly = 1) { input.detachFd() }
            verify(exactly = 0) { owner.close() }
            api.stop(3)
            api.stop(3)
            verify(exactly = 1) { owner.close() }
            assertFalse(api.runtimeRunning())
        }
        assertEquals(listOf("load:inline", "load:from-file"), CommandServer.calls.filter { it.startsWith("load:") })
    }

    @Test
    fun `missing file releases the detached descriptor before any server is created`() {
        val input = mockk<ParcelFileDescriptor>()
        val owner = mockk<ParcelFileDescriptor>(relaxed = true)
        every { input.detachFd() } returns 84
        every { ParcelFileDescriptor.adoptFd(84) } returns owner

        assertFailsWith<FileNotFoundException> {
            api.startWithConfigFile(3, input, File(temp, "missing").path, protector)
        }

        verify(exactly = 1) { owner.close() }
        assertTrue(CommandServer.calls.isEmpty())
        assertFalse(api.runtimeRunning())
    }

    @Test
    fun `service rejects startup when native runtime never requests the detached TUN`() {
        for (fromFile in listOf(false, true)) {
            val fd = if (fromFile) 86 else 85
            val input = mockk<ParcelFileDescriptor>()
            val owner = mockk<ParcelFileDescriptor>(relaxed = true)
            every { input.detachFd() } returns fd
            every { ParcelFileDescriptor.adoptFd(fd) } returns owner
            val file = File(temp, "unused.json").apply { writeText("{}") }

            assertFailsWith<IllegalStateException> {
                if (fromFile) {
                    api.startWithConfigFile(4, input, file.path, protector)
                } else {
                    api.startWithConfig(4, input, "{}", protector)
                }
            }

            verify(exactly = 1) { owner.close() }
            assertFalse(api.runtimeRunning())
        }
        assertEquals(2, CommandServer.calls.count { it == "closeService" })
    }

    @Test
    fun `failed stop requests isolated process termination and retains the owner for retry`() {
        api.startProxyMode(7, "full", protector)
        CommandServer.failures["closeService"] = IllegalStateException("busy")

        assertFalse(api.stopAndWait(7, 3000))

        verify(exactly = 1) { Process.killProcess(271) }
        assertTrue(api.runtimeRunning())
        assertTrue(api.stopAndWait(7, 3000))
        assertFalse(api.runtimeRunning())
    }

    @Test
    fun `native socket protection rejects repeated failures and releases each transported descriptor`() {
        val socket = mockk<ParcelFileDescriptor>(relaxed = true)
        every { ParcelFileDescriptor.fromFd(51) } returns socket
        every { protector.protect(socket) } returnsMany listOf(false, false, true)
        CommandServer.onLoad = { platform ->
            assertFalse(platform.localDNSTransport().raw())
            platform.clearDNSCache()
            repeat(2) {
                val failure = assertFailsWith<IllegalStateException> { platform.autoDetectInterfaceControl(51) }
                assertEquals("active VPN protect failed", failure.message)
            }
            platform.autoDetectInterfaceControl(51)
        }

        api.startProxyMode(3, "full", protector)

        verify(exactly = 3) { protector.protect(socket) }
        verify(exactly = 3) { socket.close() }
        assertTrue(api.runtimeRunning())
        api.stop(3)
    }

    @Test
    fun `probe and opera services expose independent local binders`() {
        val probe = SingboxProbeEngineService().onBind(null) as ISingboxEngineProcess
        val opera = OperaTunService().onBind(null) as ISingboxEngineProcess
        assertTrue(probe !== opera)
        assertFalse(probe.runtimeRunning())
        assertEquals(SingboxStats(), opera.stats)
    }
}
