package ru.ozero.desktop.engines.opera

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class OperaCatalogOwnershipRegressionTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `failed catalog cleanup cannot start another native listing`() {
        val allowStop = AtomicBoolean(false)
        val launches = AtomicInteger()
        val stuck = object : Process() {
            private val input = ByteArrayInputStream(byteArrayOf())
            override fun getOutputStream() = ByteArrayOutputStream()
            override fun getInputStream() = input
            override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
            override fun waitFor() = 1
            override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
                Thread.sleep(5)
                return !isAlive
            }
            override fun exitValue() = if (isAlive) error("still active") else 1
            override fun destroy() = Unit
            override fun destroyForcibly(): Process = this
            override fun isAlive() = !allowStop.get()
        }
        val completed = object : Process() {
            override fun getOutputStream() = ByteArrayOutputStream()
            override fun getInputStream() = ByteArrayInputStream(byteArrayOf())
            override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
            override fun waitFor() = 0
            override fun waitFor(timeout: Long, unit: TimeUnit) = true
            override fun exitValue() = 0
            override fun destroy() = Unit
            override fun isAlive() = false
        }
        val binary = Files.createFile(temp.resolve("opera"))
        val catalog = OperaDesktopServerCatalog(binary.toFile(), temp.resolve("work").toFile(), timeoutMs = 1) {
            if (launches.incrementAndGet() == 1) stuck else completed
        }
        try {
            val original = assertThrows(IllegalStateException::class.java) {
                runBlocking { catalog.list(OperaDesktopRegion.EU) }
            }
            assertEquals("Opera server check timed out", original.message)
            assertTrue(
                original.suppressed.any {
                    it is OperaCatalogCleanupTimeoutException && it.runtimeMayStillBeActive
                }
            )
            assertTrue(catalog.hasPendingCleanup)
            assertTrue(Files.list(temp.resolve("work")).use { it.findAny().isPresent })

            assertThrows(OperaCatalogCleanupTimeoutException::class.java) {
                runBlocking { catalog.list(OperaDesktopRegion.AS) }
            }
            assertEquals(1, launches.get(), "retained native process must retire before another catalog")
        } finally {
            allowStop.set(true)
            catalog.close()
        }
        assertTrue(!catalog.hasPendingCleanup)
        assertTrue(Files.list(temp.resolve("work")).use { it.findAny().isEmpty })
        runBlocking { catalog.list(OperaDesktopRegion.AS) }
        assertEquals(2, launches.get())
    }
}
