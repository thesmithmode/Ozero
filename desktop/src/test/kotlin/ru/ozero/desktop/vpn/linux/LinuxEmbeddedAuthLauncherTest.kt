package ru.ozero.desktop.vpn.linux

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

@Timeout(15)
class LinuxEmbeddedAuthLauncherTest {
    private var child: Process? = null

    @AfterEach
    fun cleanup() {
        LinuxAuthPromptBridge.prompt = null
        child?.destroyForcibly()
    }

    private fun start(mode: String): Process {
        assumeTrue(System.getProperty("os.name").contains("Linux") && Files.isExecutable(Path.of("/usr/bin/python3")))
        return LinuxEmbeddedAuthLauncher.launch(listOf("/usr/bin/python3", "-c", fakeAgent, mode)) {}
            .also { child = it }
    }

    @Test
    fun `socket creation failure removes private directory and preserves original error`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        val original = IOException("socket open failed")
        lateinit var directory: Path
        val failure = assertThrows(IOException::class.java) {
            LinuxEmbeddedAuthLauncher.launchWith(
                command = listOf("unused"),
                configure = {},
                openServer = { path ->
                    directory = path.parent
                    assertEquals(
                        PosixFilePermissions.fromString("rwx------"),
                        Files.getPosixFilePermissions(directory),
                    )
                    throw original
                },
            )
        }
        assertSame(original, failure)
        assertFalse(Files.exists(directory))
    }

    @Test
    fun `setup write failure waits for child and retains cleanup errors without masking failure`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        val original = IOException("setup write failed")
        val cleanup = IOException("socket cleanup failed")
        val destroyFailure = IllegalStateException("graceful stop failed")
        val process = FailingSetupProcess(original, destroyFailure)
        lateinit var directory: Path
        val failure = assertThrows(IOException::class.java) {
            LinuxEmbeddedAuthLauncher.launchWith(
                command = listOf("unused"),
                configure = {},
                startProcess = { process },
                deletePath = { path ->
                    if (path.fileName.toString() == "s") {
                        directory = path.parent
                        Files.deleteIfExists(path)
                        throw cleanup
                    }
                    Files.deleteIfExists(path)
                },
            )
        }
        assertSame(original, failure)
        assertEquals(listOf(destroyFailure, cleanup), failure.suppressed.toList())
        assertEquals(listOf("destroy", "force", "wait"), process.events)
        assertFalse(process.isAlive)
        assertFalse(Files.exists(directory))
    }

    private class FailingSetupProcess(
        private val failure: IOException,
        private val destroyFailure: RuntimeException,
    ) : Process() {
        val events = mutableListOf<String>()
        private var alive = true
        private var forced = false

        override fun getOutputStream(): OutputStream = object : OutputStream() {
            override fun write(value: Int) {
                throw failure
            }
        }

        override fun getInputStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun waitFor(): Int = error("Unexpected unbounded wait")

        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            events += "wait"
            if (forced) alive = false
            return !alive
        }

        override fun exitValue(): Int = if (alive) throw IllegalThreadStateException() else 0

        override fun destroy() {
            events += "destroy"
            throw destroyFailure
        }

        override fun destroyForcibly(): Process {
            events += "force"
            forced = true
            return this
        }

        override fun isAlive(): Boolean = alive
    }

    @Test
    fun `answers and cancellation reach repeated requests`() {
        val prompts = AtomicInteger()
        LinuxAuthPromptBridge.prompt = { request ->
            if (request != null) {
                if (prompts.incrementAndGet() == 1) request.submit(charArrayOf('o', 'k')) else request.cancel()
            }
        }
        val process = start("repeat")
        assertTrue(process.waitFor(8, TimeUnit.SECONDS))
        assertEquals(0, process.exitValue())
        assertEquals(2, prompts.get())
    }

    @Test
    fun `closed auth channel cannot leave a stalled process running`() {
        val process = start("stalled")
        assertTrue(process.waitFor(8, TimeUnit.SECONDS))
        assertTrue(process.exitValue() != 0)
    }

    @Test
    fun `invalid handshake does not display a prompt`() {
        val prompts = AtomicInteger()
        LinuxAuthPromptBridge.prompt = { if (it != null) prompts.incrementAndGet() }
        val process = start("invalid")
        assertTrue(process.waitFor(8, TimeUnit.SECONDS))
        assertEquals(0, prompts.get())
    }

    @Test
    fun `process exit dismisses outstanding request`() {
        val shown = CountDownLatch(1)
        val dismissed = CountDownLatch(1)
        LinuxAuthPromptBridge.prompt = { if (it == null) dismissed.countDown() else shown.countDown() }
        val process = start("exit")
        assertTrue(shown.await(8, TimeUnit.SECONDS))
        assertTrue(process.waitFor(8, TimeUnit.SECONDS))
        assertTrue(dismissed.await(8, TimeUnit.SECONDS))
    }

    companion object {
        private val fakeAgent = """
            import socket, sys, time
            path, secret = sys.stdin.readline().rstrip('\n').split(' ')
            s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            s.settimeout(5)
            s.connect(path)
            s.sendall(((('0' * 64) if sys.argv[1] == 'invalid' else secret) + '\n').encode())
            if sys.argv[1] == 'stalled':
                s.close()
                time.sleep(20)
                sys.exit(0)
            if sys.argv[1] == 'invalid':
                time.sleep(1)
                sys.exit(0)
            s.sendall(b'Q 0 UGFzc3dvcmQ6   QXV0aG9yaXplIGFuZCByZW1lbWJlcg==\n')
            if sys.argv[1] == 'exit':
                time.sleep(0.5)
                sys.exit(0)
            f = s.makefile('rb')
            assert f.readline() == b'A b2s=\n'
            s.sendall(b'X\nQ 0 UGFzc3dvcmQ6   QXV0aG9yaXplIGFuZCByZW1lbWJlcg==\n')
            assert f.readline() == b'C\n'
            f.close()
            s.close()
            time.sleep(0.05)
        """.trimIndent()
    }
}
