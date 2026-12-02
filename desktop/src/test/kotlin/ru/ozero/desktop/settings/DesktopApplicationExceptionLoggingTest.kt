package ru.ozero.desktop.settings

import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopApplicationExceptionLoggingTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `application installation registers the logging uncaught handler`() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        val store = DesktopLogStore(tempDir.resolve("installed-handler.log"))
        try {
            DesktopApplicationExceptionLogging.installDefaultUncaughtExceptionHandler(store)
            val installed = Thread.getDefaultUncaughtExceptionHandler()
            assertNotSame(previous, installed)

            val thread = Thread({ throw IllegalStateException("token=installed-secret") }, "desktop-installed-handler")
            thread.start()
            thread.join()

            val log = store.readRecent().joinToString("\n")
            assertTrue(log.contains("Unhandled exception on thread"))
            assertTrue(log.contains("failure: java.lang.IllegalStateException"))
            assertFalse(log.contains("installed-secret"))
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
    }

    @Test
    fun `uncaught thread failures retain stack details and delegate to the prior handler`() {
        val store = DesktopLogStore(tempDir.resolve("thread.log"))
        val delegated = AtomicBoolean(false)
        val previous = Thread.UncaughtExceptionHandler { _, _ -> delegated.set(true) }
        val handler = DesktopApplicationExceptionLogging.uncaughtExceptionHandler(store, previous)
        val failure = IllegalStateException("token=thread-secret-value")
        val thread = Thread({ throw failure }, "desktop-test-native-callback")
        thread.uncaughtExceptionHandler = handler

        thread.start()
        thread.join()

        val log = store.readRecent().joinToString("\n")
        assertTrue(delegated.get())
        assertTrue(log.contains("failure: java.lang.IllegalStateException"))
        assertTrue(log.contains("DesktopApplicationExceptionLoggingTest"))
        assertFalse(log.contains("thread-secret-value"))
    }

    @Test
    fun `coroutine failures are recorded with sanitized stack and cancellations are ignored`() {
        val store = DesktopLogStore(tempDir.resolve("coroutine.log"))
        val handler: CoroutineExceptionHandler = DesktopApplicationExceptionLogging.coroutineExceptionHandler(store)
        val failure = IllegalArgumentException("password=coroutine-secret-value")

        val supervisor = SupervisorJob()
        val scope = CoroutineScope(supervisor + Dispatchers.Default + handler)
        val failedChild = scope.launch { throw failure }
        runBlocking { failedChild.join() }
        handler.handleException(EmptyCoroutineContext, kotlinx.coroutines.CancellationException("cancelled"))
        supervisor.cancel()

        val log = store.readRecent().joinToString("\n")
        assertTrue(log.contains("Unhandled coroutine failure"))
        assertTrue(log.contains("failure: java.lang.IllegalArgumentException"))
        assertTrue(log.contains("DesktopApplicationExceptionLoggingTest"))
        assertFalse(log.contains("coroutine-secret-value"))
        assertFalse(log.contains("CancellationException"))
    }
}
