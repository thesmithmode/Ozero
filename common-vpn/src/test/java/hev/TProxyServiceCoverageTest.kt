package hev

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.PersistentLogger
import ru.ozero.enginescore.PersistentLoggers
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class TProxyServiceCoverageTest {

    @AfterEach
    fun reset() {
        TProxyService.resetForTest()
    }

    @Test
    fun loadOnceRecordsNativeLoadFailureAndDoesNotThrow() {
        TProxyService.resetForTest()

        TProxyService.loadOnce()

        assertFalse(TProxyService.libraryLoaded)
        assertNotNull(TProxyService.loadError)
    }

    @Test
    fun loadOnceIsIdempotentAfterFirstAttempt() {
        TProxyService.resetForTest()

        TProxyService.loadOnce()
        val firstError = TProxyService.loadError
        TProxyService.loadOnce()

        assertFalse(TProxyService.libraryLoaded)
        assertTrue(firstError === TProxyService.loadError || firstError == TProxyService.loadError)
    }

    @Test
    fun loadOnceRecordsSuccessfulNativeLoad() {
        val state = loadWithLibrary {
            val directory = if (File.separatorChar == '/') "lib" else "bin"
            File(System.getProperty("java.home"), "$directory/${System.mapLibraryName("javajpeg")}").absolutePath
        }

        assertTrue(state.loaded, state.error)
        assertEquals(null, state.error)
    }

    @Test
    fun loadOnceRecordsSecurityFailure() {
        val state = loadWithLibrary { throw SecurityException("blocked") }

        assertFalse(state.loaded)
        assertEquals("blocked", state.error)
    }

    @Test
    fun loadOnceRecordsUnexpectedFailureWithoutMessage() {
        val state = loadWithLibrary { throw IllegalStateException() }

        assertFalse(state.loaded)
        assertEquals("IllegalStateException: no message", state.error)
    }

    @Test
    fun loadOnceUsesExceptionTypeWhenNativeLinkErrorHasNoMessage() {
        val state = loadWithLibrary { throw UnsatisfiedLinkError() }

        assertFalse(state.loaded)
        assertEquals("UnsatisfiedLinkError", state.error)
    }

    @Test
    fun nativeStartupFailuresAreReportedToTheInstalledLoggerWithAnActionableCause() {
        val oldLogger = PersistentLoggers.instance
        val failures = mutableListOf<Pair<String, Throwable?>>()
        val messages = mutableListOf<String>()
        val logger = object : PersistentLogger {
            override fun trace(tag: String, msg: String) = Unit
            override fun debug(tag: String, msg: String) = Unit
            override fun warn(tag: String, msg: String, t: Throwable?) = Unit
            override fun info(tag: String, msg: String) {
                messages.add(msg)
            }
            override fun error(tag: String, msg: String, t: Throwable?) {
                failures.add(msg to t)
            }
        }
        try {
            PersistentLoggers.instance = logger
            val errors = listOf(UnsatisfiedLinkError("missing"), SecurityException(), IllegalStateException("bad ABI"))
            for (failure in errors) {
                val state = loadWithLibrary { throw failure }
                assertFalse(state.loaded)
                val reason = checkNotNull(state.error)
                assertTrue(reason.isNotEmpty())
                assertTrue(failures.last().second === failure)
                assertTrue(failures.last().first.contains(reason))
            }
            assertEquals(3, failures.size)
            assertEquals(3, messages.count { it.startsWith("loadLibrary begin") })
        } finally {
            PersistentLoggers.instance = oldLogger
        }
    }

    @Test
    fun vendorDiagnosticsKeepOnlyBasenamesAndStopReadingAfterThirtyMatches() {
        val rows = sequence {
            yield("1000-2000 r-xp 0 00:00 0 /private/user/ordinary.so")
            for (i in 1..30) yield("1000-2000 r-xp 0 00:00 0 /private/user/libGL$i.so")
            error("diagnostics read beyond their advertised limit")
        }
        val summary = TProxyService.vendorMapSummary(rows)
        assertEquals((1..30).map { "libGL$it.so" }, summary.lines().drop(1))
        assertFalse(summary.contains("/private"))
        assertEquals("proc/maps vendor: none", TProxyService.vendorMapSummary(sequenceOf("anonymous")))
    }

    private data class LoadState(val loaded: Boolean, val error: String?)

    private fun loadWithLibrary(resolve: () -> String): LoadState {
        val service = TProxyService::class.java
        val requests = mutableListOf<String>()
        val loader = object : ClassLoader(service.classLoader) {
            override fun findLibrary(libname: String): String {
                requests += libname
                return resolve()
            }

            fun defineService(): Class<*> {
                val bytes = checkNotNull(service.getResourceAsStream("TProxyService.class")).use { it.readBytes() }
                return defineClass(service.name, bytes, 0, bytes.size)
            }
        }
        val isolated = loader.defineService()
        isolated.getMethod("loadOnce").invoke(null)
        assertEquals(listOf("hev-ozero-socks5-tunnel"), requests)
        return LoadState(
            loaded = isolated.getMethod("getLibraryLoaded").invoke(null) as Boolean,
            error = isolated.getMethod("getLoadError").invoke(null) as String?,
        )
    }

    @Test
    fun redactProcMapsLineKeepsOnlyMappedFileName() {
        assertEquals("libvendor.so", redactProcMapsLine("1000-2000 r-xp 0 00:00 0 /vendor/lib/libvendor.so"))
        assertEquals("[anonymous]", redactProcMapsLine("1000-2000 r-xp 0 00:00 0"))
    }

    private fun redactProcMapsLine(line: String): String {
        val method = TProxyService::class.java.getDeclaredMethod("redactProcMapsLine", String::class.java)
        method.isAccessible = true
        return method.invoke(TProxyService, line) as String
    }

    private fun TProxyService.resetForTest() {
        setField("libraryLoaded", false)
        setField("loadError", null)
        setField("loadAttempted", false)
    }

    private fun setField(name: String, value: Any?) {
        val field = TProxyService::class.java.getDeclaredField(name)
        field.isAccessible = true
        field.set(TProxyService, value)
    }
}
