package ru.ozero.desktop.engines.opera

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class OperaCatalogFailureBoundaryTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `reader failure closes the stream and removes the invocation directory`() {
        val binary = Files.createFile(temp.resolve("opera"))
        var streamClosed = false
        val input = object : InputStream() {
            override fun read(): Int = throw IOException("fixture read failure")
            override fun close() {
                streamClosed = true
            }
        }
        val process = CompletedProcess(input)
        lateinit var invocation: Path
        val catalog = OperaDesktopServerCatalog(binary.toFile(), temp.resolve("work").toFile()) {
            invocation = it.directory().toPath()
            process
        }

        val failure = assertThrows(IOException::class.java) {
            runBlocking { catalog.list(OperaDesktopRegion.EU) }
        }
        assertEquals("Opera server listing output rejected", failure.message)
        assertTrue(generateSequence<Throwable>(failure) { it.cause }.any { it.message == "fixture read failure" })
        assertTrue(streamClosed)
        assertTrue(process.forced)
        assertFalse(Files.exists(invocation))
    }

    private class CompletedProcess(private val input: InputStream) : Process() {
        @Volatile
        var forced = false
        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = input
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun waitFor(): Int = 0
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = true
        override fun exitValue(): Int = 0
        override fun destroy() = Unit
        override fun destroyForcibly(): Process {
            forced = true
            return this
        }
        override fun isAlive(): Boolean = false
    }
}
