package ru.ozero.desktop.vpn.linux

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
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
            """.trimIndent()
    }
}
