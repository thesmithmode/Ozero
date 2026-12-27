package ru.ozero.desktop

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult

internal class DesktopDiagnosticOrderingTest : MainDesktopActionFixture() {
    @Test
    fun `writes read the log only while visible and opening refreshes it`() = runBlocking {
        with(desktop) {
            val reads = AtomicInteger()
            readDesktopLog = {
                reads.incrementAndGet()
                desktopLogStore.readRecent()
            }
            withContext(Dispatchers.Main) {
                recordDesktopEvent(DesktopLogStore.Level.INFO, "Test", "hidden-event")
                recordDesktopFailure("Test", "hidden-failure", IllegalStateException("fixture"))
            }
            coroutineScope.coroutineContext.job.children.toList().joinAll()
            assertEquals(0, reads.get())
            withContext(Dispatchers.Main) {
                navigationState.openHomeDestination(SettingsDestination.Logs)
                refreshDesktopLogs()
            }
            coroutineScope.coroutineContext.job.children.toList().joinAll()
            assertEquals(1, reads.get())
            assertTrue(desktopLogEntries.any { it.contains("hidden-event") })
            assertTrue(desktopLogEntries.any { it.contains("hidden-failure") })
            withContext(Dispatchers.Main) {
                recordDesktopEvent(DesktopLogStore.Level.INFO, "Test", "visible-event")
            }
            coroutineScope.coroutineContext.job.children.toList().joinAll()
            assertEquals(2, reads.get())
            assertTrue(desktopLogEntries.any { it.contains("visible-event") })
        }
    }

    @Test
    fun `probe diagnostic records only its allowlisted category`() = runBlocking {
        with(desktop) {
            withContext(Dispatchers.Main) {
                recordLinuxProbeReason(
                    LinuxPolicyProbeResult.Unavailable(
                        "private.example 192.0.2.5 secret", reason = LinuxPolicyProbeResult.Reason.TLS,
                    ),
                )
            }
            coroutineScope.coroutineContext.job.children.toList().joinAll()
            val stored = desktopLogStore.readRecent().joinToString("\n")
            assertTrue("linux_probe reason=tls" in stored)
            assertTrue("private.example" !in stored && "192.0.2.5" !in stored && "secret" !in stored)
        }
    }

    @Test
    fun `clear and refresh respect the order of pending diagnostic writes`() = runBlocking {
        with(desktop) {
            withContext(Dispatchers.Main) {
                navigationState.openHomeDestination(SettingsDestination.Logs)
                repeat(12) {
                    recordDesktopEvent(DesktopLogStore.Level.INFO, "Test", "before-clear-$it")
                    refreshDesktopLogs()
                }
                recordDesktopFailure("Test", "before-clear-failure", IllegalStateException("before-clear"))
                clearDesktopLogs()
                recordDesktopEvent(DesktopLogStore.Level.INFO, "Test", "after-clear")
                refreshDesktopLogs()
            }
            coroutineScope.coroutineContext.job.children.toList().joinAll()
            val stored = desktopLogStore.readRecent()
            assertTrue(stored.single().endsWith("after-clear"))
            assertEquals(stored, desktopLogEntries)
            assertNull(desktopLogError)
        }
    }

    @Test
    fun `a delayed refresh cannot restore entries after clear`() = runBlocking {
        with(desktop) {
            desktopLogStore.append(DesktopLogStore.Level.INFO, "Test", "before-clear")
            val reading = CountDownLatch(1)
            val release = CountDownLatch(1)
            readDesktopLog = {
                val snapshot = desktopLogStore.readRecent()
                reading.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                snapshot
            }
            try {
                withContext(Dispatchers.Main) { refreshDesktopLogs() }
                assertTrue(withContext(Dispatchers.IO) { reading.await(10, TimeUnit.SECONDS) })
                withContext(Dispatchers.Main) { clearDesktopLogs() }
            } finally {
                release.countDown()
            }
            diagnosticQueue.awaitPending()
            assertTrue(desktopLogStore.readRecent().isEmpty())
            assertTrue(desktopLogEntries.isEmpty())
            assertNull(desktopLogError)
        }
    }
}
