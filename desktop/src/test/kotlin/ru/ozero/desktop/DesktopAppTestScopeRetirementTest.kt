package ru.ozero.desktop

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class DesktopAppTestScopeRetirementTest {
    @TempDir
    lateinit var home: Path

    @Test
    fun `temporary home retirement waits for an already running diagnostic filesystem write`() {
        val owner = SupervisorJob()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val waiting = CountDownLatch(1)
        val path = home.resolve("AppData/Ozero/desktop.log")
        val worker = Executors.newSingleThreadExecutor()
        val dispatcher = worker.asCoroutineDispatcher()
        val scope = CoroutineScope(owner + dispatcher)
        val writer = scope.launch {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            Files.createDirectories(path.parent)
            Files.writeString(path, "diagnostic append completed")
        }
        val waiter = Executors.newSingleThreadExecutor()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            // Disposal has requested cancellation; ordinary blocking writes do not stop immediately.
            owner.cancel()
            val retired = waiter.submit {
                waiting.countDown()
                retireDesktopAppTestScope(owner)
            }
            assertTrue(waiting.await(5, TimeUnit.SECONDS))
            assertThrows(TimeoutException::class.java) { retired.get(150, TimeUnit.MILLISECONDS) }
            assertTrue(Files.notExists(path))
            release.countDown()
            retired.get(5, TimeUnit.SECONDS)
            assertTrue(owner.isCompleted && writer.isCompleted)
            assertEquals("diagnostic append completed", Files.readString(path))
            // As in JUnit's temporary-directory teardown, removal only occurs after the writer retires.
            Files.delete(path)
            Files.delete(path.parent)
            Files.delete(path.parent.parent)
            assertTrue(Files.notExists(path.parent.parent))
        } finally {
            release.countDown()
            try {
                retireDesktopAppTestScope(owner)
            } finally {
                dispatcher.close()
                waiter.shutdownNow()
            }
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS))
            assertTrue(waiter.awaitTermination(5, TimeUnit.SECONDS))
        }
    }
}
