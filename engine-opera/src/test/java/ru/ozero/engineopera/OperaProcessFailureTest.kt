package ru.ozero.engineopera

import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.verify
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class OperaProcessFailureTest {
    @TempDir
    lateinit var temp: File

    private fun executable() = File(temp, "opera").apply {
        writeText("#!/bin/sh\nexit 0\n")
        check(setExecutable(true))
    }

    private fun withSubprocess(block: (Process, SubprocessOperaProxyLauncher) -> Unit) {
        val process = mockk<Process>(relaxUnitFun = true)
        val launcher = SubprocessOperaProxyLauncher(executable(), File(temp, "work"))
        every { process.destroyForcibly() } returns process
        mockkConstructor(ProcessBuilder::class) {
            every { anyConstructed<ProcessBuilder>().start() } returns process
            block(process, launcher)
        }
    }

    @Test
    fun `broken stdin aborts launch and removes any temporary server file`() = withSubprocess { process, launcher ->
        val stdin = mockk<OutputStream>()
        every { process.outputStream } returns stdin
        every { stdin.close() } throws IOException("pipe closed")
        for (endpoint in listOf(null, "example.com,192.0.2.7:443")) {
            val config = OperaProxyConfig(serverAddress = endpoint)
            val failure = assertFailsWith<IOException> { launcher.launch(config, 18080) }
            assertEquals("pipe closed", failure.message)
            assertTrue(temp.listFiles().orEmpty().none { it.extension == "csv" })
        }
        verify(exactly = 2) { process.destroyForcibly() }
    }

    @Test
    fun `failed forced stop still removes server file`() = withSubprocess { process, launcher ->
        every { process.outputStream } returns OutputStream.nullOutputStream()
        every { process.inputStream } returns byteArrayOf().inputStream()
        every { process.waitFor(500, TimeUnit.MILLISECONDS) } returns false
        every { process.isAlive } returns true
        val proxy = launcher.launch(OperaProxyConfig(serverAddress = "example.com,192.0.2.7:443"), 18080)
        assertNull(proxy.exitCode)
        val failure = assertFailsWith<IllegalStateException> { proxy.stop() }
        assertEquals("opera process did not stop", failure.message)
        verify(exactly = 1) { process.destroyForcibly() }
        every { process.isAlive } returns false
        every { process.exitValue() } throws IllegalThreadStateException("exit status pending")
        assertNull(proxy.exitCode)
        every { process.exitValue() } returns 17
        assertEquals(17, proxy.exitCode)
        assertTrue(temp.listFiles().orEmpty().none { it.extension == "csv" })
    }

    @Test
    fun `unreadable working directory fails closed before launch`() {
        val unreadable = object : File(temp, "work") {
            override fun list(): Array<String>? = null
        }
        val launcher = SubprocessOperaProxyLauncher(executable(), unreadable)
        val failure = assertFailsWith<IllegalStateException> { launcher.launch(OperaProxyConfig(), 18080) }
        assertEquals("opera working directory must be empty", failure.message)
    }

    @Test
    fun `catalog reports when its scratch directory cannot be created`() = runBlocking {
        val work = object : File(temp, "catalog") {
            override fun isDirectory(): Boolean {
                val exists = super.isDirectory()
                // Another owner replaces the directory between validation and scan setup.
                check(delete())
                writeText("occupied")
                return exists
            }
        }
        check(work.mkdir())
        val catalog = SubprocessOperaProxyServerCatalog(executable(), work)
        val error = assertFailsWith<IllegalStateException> { catalog.list(OperaRegion.EU) }
        assertEquals("Opera server check directory unavailable", error.message)
    }

    @Test
    fun `catalog interrupts a reader left blocked after process exit`() = withSubprocess { process, _ ->
        val entered = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val pipe = object : InputStream() {
            override fun read(): Int {
                entered.countDown()
                try {
                    Thread.sleep(10000L)
                } catch (_: InterruptedException) {
                    interrupted.countDown()
                    Thread.currentThread().interrupt()
                }
                return -1
            }
        }
        every { process.inputStream } returns pipe
        every { process.waitFor(any<Long>(), TimeUnit.MILLISECONDS) } answers { entered.await(5, TimeUnit.SECONDS) }
        every { process.isAlive } returns false
        val work = File(temp, "catalog")
        val catalog = SubprocessOperaProxyServerCatalog(executable(), work)
        val error = assertFailsWith<IOException> { runBlocking { catalog.list(OperaRegion.EU) } }
        assertEquals("Opera server check output did not close", error.message)
        assertTrue(interrupted.await(5, TimeUnit.SECONDS))
        assertTrue(work.listFiles().orEmpty().isEmpty())
    }
}
