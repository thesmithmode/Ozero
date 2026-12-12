package ru.ozero.app.warp

import android.app.Service
import android.content.Intent
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockkConstructor
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.verify
import org.amnezia.awg.GoBackend
import org.amnezia.awg.ProxyGoBackend
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import ru.ozero.commonvpn.OzeroNotificationFactory
import ru.ozero.enginewarp.WarpEngineServiceActions
import ru.ozero.enginewarp.IWarpEngineProcess
import ru.ozero.enginewarp.WarpTurnOnResult
import java.io.File
import java.io.IOException
import java.net.URLClassLoader
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal object HostAwg {
    val handler = ThreadLocal<(String, Int) -> Int>()

    @JvmStatic
    fun record(name: String, value: Int): Int = checkNotNull(handler.get())(name, value)
}

class WarpHostRuntimeTest {
    @TempDir lateinit var directory: File
    private lateinit var service: Service
    private val calls = mutableListOf<String>()
    private val responses = mutableMapOf<String, Int>()
    private val failures = mutableMapOf<String, Int>()
    private val tun = mockk<ParcelFileDescriptor>(relaxUnitFun = true) { every { detachFd() } returns 37 }

    private fun compileLibrary(): File {
        val headers = File(System.getProperty("java.home"), "include")
        val source = directory.resolve("host-awg.c")
        requireNotNull(javaClass.getResourceAsStream("/warp/host-awg.c")).use { source.writeBytes(it.readBytes()) }
        val binary = directory.resolve("libam-go.so")
        val compiler = ProcessBuilder(
            "cc", "-shared", "-fPIC", "-I$headers", "-I${headers.resolve("linux")}",
            source.absolutePath, "-o", binary.absolutePath,
        ).redirectErrorStream(true).start()
        val output = compiler.inputStream.bufferedReader().use { it.readText() }
        assertEquals(0, compiler.waitFor(), output)
        return binary
    }

    private fun withService(library: File, block: (IWarpEngineProcess) -> Unit) {
        // Use the unmodified production class files. Only library lookup belongs to this loader.
        val isolated = listOf(WarpEngineService::class.java, GoBackend::class.java, ProxyGoBackend::class.java)
        val urls = isolated.map { it.protectionDomain.codeSource.location }.distinct().toTypedArray()
        val loader = object : URLClassLoader(urls, javaClass.classLoader) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> {
                if (isolated.none { name == it.name || name.startsWith(it.name + "$") }) {
                    return super.loadClass(name, resolve)
                }
                return findLoadedClass(name) ?: findClass(name)
            }

            override fun findLibrary(libname: String): String? =
                if (libname == "am-go") library.absolutePath else super.findLibrary(libname)
        }
        try {
            service = loader.loadClass(WarpEngineService::class.java.name).getConstructor().newInstance() as Service
            block(service.onBind(Intent()) as IWarpEngineProcess)
        } finally {
            (loader as AutoCloseable).close()
        }
    }

    private fun runtime(block: (IWarpEngineProcess) -> Unit) {
        HostAwg.handler.set { name, value ->
            calls.add("$name:$value")
            val remaining = failures[name] ?: 0
            if (remaining > 0) {
                failures[name] = remaining - 1
                throw IllegalStateException(name)
            }
            responses[name] ?: 0
        }
        try {
            withService(compileLibrary(), block)
        } finally {
            HostAwg.handler.remove()
        }
    }

    @Test
    fun missingLibraryReturnsVersionErrorAndPreservesCallerDescriptor() {
        withService(directory.resolve("missing.so")) { api ->
            assertEquals("error", api.version())
            assertFailsWith<UnsatisfiedLinkError> { api.turnOn(tun, "wg", "ini", "path") }
            verify(exactly = 0) { tun.detachFd() }
            verify(exactly = 0) { tun.close() }
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun zeroHandleOwnsBothSocketCopiesAndOnlyReleasesOnce() = runtime { api ->
        val v4 = mockk<ParcelFileDescriptor>()
        val v6 = mockk<ParcelFileDescriptor>()
        responses["v4"] = 41
        responses["v6"] = 61
        mockkStatic(ParcelFileDescriptor::class) {
            every { ParcelFileDescriptor.fromFd(41) } returns v4
            every { ParcelFileDescriptor.fromFd(61) } returns v6
            assertEquals(WarpTurnOnResult(0, v4, v6), api.turnOnAndGetSockets(tun, "wg", "ini", "path"))
            assertEquals(v4, api.socketV4Fd(0))
            assertEquals(v6, api.socketV6Fd(0))
            verify(exactly = 2) { ParcelFileDescriptor.fromFd(41) }
            verify(exactly = 2) { ParcelFileDescriptor.fromFd(61) }
        }
        api.turnOff(0)
        api.turnOff(0)
        assertEquals(listOf("on:37", "v4:0", "v6:0", "v4:0", "v6:0", "off:0"), calls)
        verify(exactly = 1) { tun.detachFd() }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun negativeHandleSkipsSocketLookupAndInvalidDescriptorsNeverGetCopied() = runtime { api ->
        responses["on"] = -7
        assertEquals(WarpTurnOnResult(-7, null, null), api.turnOnAndGetSockets(tun, "wg", "ini", "path"))
        api.turnOff(-7)
        assertEquals(listOf("on:37"), calls)
        responses["on"] = 5
        responses["v6"] = -1
        val next = mockk<ParcelFileDescriptor> { every { detachFd() } returns 38 }
        assertEquals(WarpTurnOnResult(5, null, null), api.turnOnAndGetSockets(next, "wg", "ini", "path"))
        assertNull(api.socketV4Fd(5))
        assertNull(api.socketV6Fd(5))
        api.turnOff(5)
        assertEquals("off:5", calls.last())
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun socketLookupAndDuplicationFailuresLeaveTunnelReleasable() = runtime { api ->
        responses["v4"] = 41
        responses["v6"] = 61
        failures["v4"] = 1
        mockkStatic(ParcelFileDescriptor::class) {
            every { ParcelFileDescriptor.fromFd(any()) } throws IOException("bad fd")
            assertEquals(WarpTurnOnResult(0, null, null), api.turnOnAndGetSockets(tun, "wg", "ini", "path"))
            assertNull(api.socketV4Fd(0))
            assertNull(api.socketV6Fd(0))
        }
        api.turnOff(0)
        assertEquals(listOf("on:37", "v4:0", "v6:0", "v4:0", "v6:0", "off:0"), calls)
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun failedTunnelCleanupRejectsNewStartsAndRetainsHandleForRetry() = runtime { api ->
        assertEquals(0, api.turnOn(tun, "wg", "ini", "path"))
        failures["off"] = 6
        val rejected = mockk<ParcelFileDescriptor>(relaxUnitFun = true)
        val combined = mockk<ParcelFileDescriptor>(relaxUnitFun = true)
        assertEquals(-1, api.turnOn(rejected, "wg", "ini", "path"))
        assertEquals(WarpTurnOnResult(-1, null, null), api.turnOnAndGetSockets(combined, "wg", "ini", "path"))
        assertEquals(-1, api.startProxy("wg", "ini", "path", 2080))
        for (descriptor in listOf(rejected, combined)) {
            verify(exactly = 1) { descriptor.close() }
            verify(exactly = 0) { descriptor.detachFd() }
        }
        assertEquals(listOf("on:37") + List(6) { "off:0" }, calls)
        api.turnOff(0)
        api.turnOff(0)
        assertEquals(7, calls.count { it == "off:0" })
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun proxyCleanupRetriesStopAndWaitsForRestartCooldown() = runtime { api ->
        mockkStatic(SystemClock::class) {
            every { SystemClock.elapsedRealtime() } returnsMany listOf(100L, 180L, 800L, 1300L)
            every { SystemClock.sleep(any()) } returns Unit
            assertEquals(0, api.startProxy("wg", "ini", "path", 2080))
            failures["stop"] = 1
            assertEquals(0, api.turnOn(tun, "wg", "ini", "path"))
            assertEquals(
                listOf("protect:1", "proxy:2080", "reset:0", "stop:0", "reset:0", "stop:0", "on:37"),
                calls,
            )
            api.turnOff(0)
            responses["proxy"] = -2
            assertEquals(-2, api.startProxy("wg", "ini", "path", 1080))
            verify(exactly = 1) { SystemClock.sleep(220L) }
            verify(exactly = 1) { SystemClock.sleep(any()) }
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun failedResetWithSuccessfulStopRefusesReplacementUntilAnotherRequest() = runtime { api ->
        assertEquals(0, api.startProxy("wg", "ini", "path", 1080))
        failures["reset"] = 1
        assertEquals(-1, api.startProxy("wg", "ini", "path", 2080))
        assertEquals(listOf("protect:1", "proxy:1080", "reset:0", "stop:0"), calls)
        assertEquals(0, api.startProxy("wg", "ini", "path", 3080))
        api.resetProxyGlobals()
        api.stopProxy()
        assertEquals(listOf("protect:1", "proxy:3080", "reset:0", "stop:0"), calls.takeLast(4))
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun persistentStopErrorsKeepProxyOwnedAndVersionFailuresAreContained() = runtime { api ->
        assertEquals("null", api.version())
        responses["version"] = 1
        assertEquals("test-awg", api.version())
        failures["version"] = 1
        assertEquals("error", api.version())
        assertEquals(0, api.startProxy("wg", "ini", "path", 1080))
        failures["stop"] = 2
        assertEquals(-1, api.turnOn(tun, "wg", "ini", "path"))
        verify(exactly = 1) { tun.close() }
        api.stopProxy()
        assertEquals(3, calls.count { it == "stop:0" })
        assertTrue(calls.none { it.startsWith("on:") })
    }

    private fun queueShutdownTasks(): MutableMap<String, () -> Unit> {
        val tasks = mutableMapOf<String, () -> Unit>()
        val field = service.javaClass.getDeclaredField("shutdownCoordinator").apply { isAccessible = true }
        val coordinator = field.get(service)
        val enqueue: (String, () -> Unit) -> Unit = { name, callback ->
            assertNull(tasks.put(name, callback))
        }
        // Keep the real shutdown callbacks and execute the two tasks under test control.
        coordinator.javaClass.getDeclaredField("launchTask").apply { isAccessible = true }.set(coordinator, enqueue)
        coordinator.javaClass.getDeclaredField("waitForTimeout").apply { isAccessible = true }.set(coordinator, {})
        return tasks
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun serviceStopUnbindAndDestroyShareOneSuccessfulCleanup() = runtime { api ->
        val tasks = queueShutdownTasks()
        val intent = mockk<Intent>()
        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(null, 0, 1))
        every { intent.action } returns WarpEngineServiceActions.START_SESSION
        mockkConstructor(OzeroNotificationFactory::class) {
            every { anyConstructed<OzeroNotificationFactory>().enterForeground(service) } returns true
            assertEquals(Service.START_NOT_STICKY, service.onStartCommand(intent, 0, 2))
            verify(exactly = 1) { anyConstructed<OzeroNotificationFactory>().enterForeground(service) }
        }
        assertTrue(tasks.isEmpty())
        assertEquals(0, api.turnOn(tun, "wg", "ini", "path"))
        every { intent.action } returns WarpEngineServiceActions.STOP_SESSION
        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(intent, 0, 3))
        assertEquals(false, service.onUnbind(intent))
        service.onDestroy()
        assertEquals(setOf("warp-runtime-watchdog", "warp-runtime-cleanup"), tasks.keys)
        mockkStatic(Process::class) {
            justRun { Process.killProcess(any()) }
            tasks.getValue("warp-runtime-cleanup")()
            tasks.getValue("warp-runtime-watchdog")()
            verify(exactly = 0) { Process.killProcess(any()) }
        }
        assertEquals(listOf("on:37", "off:0"), calls)
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun unconfirmedShutdownRequestsOnlyOneTerminationForTheIsolatedProcess() = runtime { api ->
        val tasks = queueShutdownTasks()
        assertEquals(0, api.startProxy("wg", "ini", "path", 2080))
        failures["stop"] = 2
        service.onUnbind(null)
        service.onDestroy()
        mockkStatic(Process::class) {
            every { Process.myPid() } returns 3456
            justRun { Process.killProcess(any()) }
            tasks.getValue("warp-runtime-cleanup")()
            tasks.getValue("warp-runtime-watchdog")()
            verify(exactly = 1) { Process.killProcess(3456) }
            api.forceTerminate()
            verify(exactly = 2) { Process.killProcess(3456) }
        }
        assertEquals(listOf("reset:0", "stop:0", "reset:0", "stop:0"), calls.takeLast(4))
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun tunnelThatSurvivesBothShutdownAttemptsRequiresTermination() = runtime { api ->
        val tasks = queueShutdownTasks()
        assertEquals(0, api.turnOn(tun, "wg", "ini", "path"))
        failures["off"] = 2
        service.onDestroy()
        mockkStatic(Process::class) {
            every { Process.myPid() } returns 3456
            justRun { Process.killProcess(any()) }
            tasks.getValue("warp-runtime-cleanup")()
            tasks.getValue("warp-runtime-watchdog")()
            verify(exactly = 1) { Process.killProcess(3456) }
        }
        assertEquals(listOf("on:37", "off:0", "off:0"), calls)
    }
}
